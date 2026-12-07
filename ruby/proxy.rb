#!/usr/bin/env ruby
# Calendar - GB: your own proxy. It fetches a Google Calendar by its secret iCal address and answers the watch
# with the events as a small piece of JSON, see ../PROTOCOL.md.
#
#   ruby proxy.rb
#
# Settings come from the environment: PORT (8080), PROXY_SECRET, and ICAL_TEST_FEED for the tests in ../test.

require 'cgi/escape'
require 'date'
require 'json'
require 'net/http'
require 'set'
require 'socket'
require 'uri'

module CalendarProxy
  module_function

  TIMEOUT = 8
  MAX_BYTES = 8 * 1024 * 1024
  DAY = 86_400
  TEXT_MAX = 40
  DESC_MAX = 80
  ALWAYS_SENT = 3
  # An all-day event is not over everywhere on earth until 14 hours after its end in UTC
  ALLDAY_SLACK = 14 * 3600

  CALENDAR_URL = %r{\Ahttps://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics\z}.freeze
  HOLIDAY_URL = 'https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics'
  WEEKDAYS = %w[SU MO TU WE TH FR SA].freeze # in the order of Date#wday
  ENTITIES = {
    'nbsp' => ' ', 'ndash' => "–", 'mdash' => "—", 'hellip' => "…", 'euro' => "€",
    'lsquo' => "‘", 'rsquo' => "’", 'ldquo' => "“", 'rdquo' => "”"
  }.freeze
  STATUS_TEXT = {
    200 => 'OK', 400 => 'Bad Request', 403 => 'Forbidden', 404 => 'Not Found', 413 => 'Payload Too Large',
    422 => 'Unprocessable Entity', 501 => 'Not Implemented', 502 => 'Bad Gateway', 504 => 'Gateway Timeout'
  }.freeze

  ZONEINFO = '/usr/share/zoneinfo'
  # Ruby reads time zones only through ENV['TZ'], which is shared by all threads
  TZ_LOCK = Mutex.new

  # start is the wall clock time, held in a UTC Time. zone is nil for an all-day event, :utc, or a zone file.
  Event = Struct.new(:uid, :start, :zone, :length, :rule, :exdates, :recurrence_id,
                     :title, :location, :description, :cancelled) do
    def all_day?
      zone.nil?
    end
  end

  # --- iCal

  def unfold(ics)
    ics.split(/\r\n|\r|\n/).each_with_object([]) do |line, lines|
      if line.start_with?(' ', "\t") && !lines.empty?
        lines.last << line[1..]
      elsif !line.empty?
        lines << line
      end
    end
  end

  # 'DTSTART;TZID=Europe/Amsterdam:20261207T090000' -> ['DTSTART', {'TZID' => 'Europe/Amsterdam'}, '20261207T090000']
  def split_line(line)
    m = /\A((?:[^":]|"[^"]*")*):/.match(line) # a colon inside quotes is part of a parameter
    return [line.upcase, {}, ''] unless m

    name, *params = m[1].split(';')
    params = params.map do |param|
      key, _, value = param.partition('=')
      [key.upcase, value.delete('"')]
    end
    [name.to_s.upcase, params.to_h, m.post_match]
  end

  def parse(ics)
    lines = unfold(ics)
    calendar_zone = :utc
    if (line = lines.find { |l| l.upcase.start_with?('X-WR-TIMEZONE:') })
      calendar_zone = zone(line.split(':', 2)[1].strip, :utc)
    end

    events = []
    props = nil
    depth = 0 # inside a VALARM or other block within the event
    lines.each do |line|
      name, params, value = split_line(line)
      case name
      when 'BEGIN'
        if props
          depth += 1
        elsif value.casecmp?('VEVENT')
          props = []
        end
      when 'END'
        if depth.positive?
          depth -= 1
        elsif props && value.casecmp?('VEVENT')
          event = build_event(props, calendar_zone)
          events << event if event
          props = nil
        end
      else
        props << [name, params, value] if props && depth.zero?
      end
    end
    events
  end

  def build_event(props, calendar_zone)
    event = Event.new('', nil, nil, 0, nil, Set.new, nil, '', '', '', false)
    finish = duration = nil
    props.each do |name, params, value|
      case name
      when 'DTSTART' then event.start, event.zone = parse_time(value, params, calendar_zone)
      when 'DTEND' then finish = parse_time(value, params, calendar_zone)
      when 'DURATION' then duration = parse_duration(value)
      when 'UID' then event.uid = value
      when 'RRULE' then event.rule = parse_rule(value)
      when 'EXDATE' then value.split(',').each { |v| event.exdates << to_epoch(*parse_time(v, params, calendar_zone)) }
      when 'RECURRENCE-ID' then event.recurrence_id = to_epoch(*parse_time(value, params, calendar_zone))
      when 'SUMMARY' then event.title = clean(value)
      when 'LOCATION' then event.location = clean(value)
      when 'DESCRIPTION' then event.description = clean(strip_html(value), DESC_MAX)
      when 'STATUS' then event.cancelled = value.casecmp?('CANCELLED')
      end
    end
    return unless event.start

    event.length =
      if finish
        end_time, end_zone = finish
        # With a date at either end it is whole days; else real time, so 1:00-3:00 over a clock change is 1 hour
        if event.all_day? || end_zone.nil?
          end_time.to_i - event.start.to_i
        else
          to_epoch(end_time, end_zone) - to_epoch(event.start, event.zone)
        end
      elsif duration
        duration
      else
        event.all_day? ? DAY : 0
      end
    event.length = 0 if event.length.negative?
    event
  rescue ArgumentError
    nil
  end

  # A DATE or DATE-TIME -> [wall clock time, zone]. A time ending in Z is UTC; without TZID it is the calendar's zone.
  def parse_time(value, params, default_zone)
    value = value.strip
    m = /\A(\d{4})(\d\d)(\d\d)(?:T(\d\d)(\d\d)(\d\d))?/.match(value)
    raise ArgumentError, 'not a date' unless m

    date = m.captures.first(3).map(&:to_i)
    return [Time.utc(*date), nil] if params['VALUE'] == 'DATE' || m[4].nil?

    time = Time.utc(*date, *m.captures.last(3).map(&:to_i))
    return [time, :utc] if value.end_with?('Z')

    [time, zone(params['TZID'], default_zone)]
  end

  # P1W, P1DT2H, PT30M -> seconds
  def parse_duration(value)
    m = /\A[+-]?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?\z/.match(value.strip.upcase)
    return 0 unless m

    weeks, days, hours, minutes, seconds = m.captures.map(&:to_i)
    ((weeks * 7 + days) * 24 + hours) * 3600 + minutes * 60 + seconds
  end

  def parse_rule(value)
    rule = value.upcase.split(';').map { |part| part.split('=', 2) }.select { |pair| pair.size == 2 }.to_h
    rule unless rule.empty?
  end

  # Unescapes a TEXT value, puts it on one line and cuts it to max characters
  def clean(value, max = TEXT_MAX)
    text = value.gsub(/\\([nN,;\\])/) { 'nN'.include?($1) ? ' ' : $1 }.split.join(' ')
    text.length > max ? "#{text[0, max - 2].rstrip}.." : text
  end

  # Google sends HTML for descriptions written on the web
  def strip_html(value)
    value = value.gsub(%r{<br\s*/?>|</p>|</li>|</div>}i, ' ').gsub(/<[^>]*>/, '')
    value = value.gsub(/&(\w+);/) { ENTITIES.fetch($1, $&) }
    CGI.unescapeHTML(value).tr(" ", ' ')
  end

  # --- Time zones

  # The zone file for a TZID; a zone this system does not know falls back to the calendar's zone
  def zone(name, fallback)
    return fallback if name.nil? || name.empty? || name.include?('..')

    path = File.join(ZONEINFO, name)
    File.file?(path) ? path : fallback
  end

  # Wall clock time in a zone -> seconds since 1970. A time in the hour that is repeated in autumn is the first
  # one; a time in the hour skipped in spring uses the offset from before the change.
  def to_epoch(time, zone)
    return time.to_i if zone.nil? || zone == :utc

    TZ_LOCK.synchronize do
      saved = ENV['TZ']
      ENV['TZ'] = ":#{zone}"
      local = Time.local(time.year, time.month, time.day, time.hour, time.min, time.sec).to_i
      # Time.local takes the second of a repeated hour: try the offset from a day before
      earlier = time.to_i - Time.at(local - DAY).utc_offset
      earlier < local && Time.at(earlier).utc_offset == time.to_i - earlier ? earlier : local
    ensure
      ENV['TZ'] = saved
    end
  end

  # --- Repeating events

  # The starts (seconds since 1970) of a repeating event that may overlap lo..hi
  def occurrences(event, lo, hi)
    rule = event.rule
    freq = rule['FREQ']
    interval = [rule['INTERVAL'].to_i, 1].max
    count = rule['COUNT'].to_i
    last = rule_until(rule['UNTIL'], event.zone)
    weekdays = by_day(rule['BYDAY'])
    month_days = numbers(rule['BYMONTHDAY'])
    months = numbers(rule['BYMONTH'])
    positions = numbers(rule['BYSETPOS'])
    week_start = WEEKDAYS.index(rule['WKST']) || 1
    first = event.start.to_date
    time_of_day = event.start.to_i % DAY
    wall = ->(day) { Time.utc(day.year, day.month, day.day) + time_of_day }

    # Without COUNT, the periods that are over before lo can be skipped
    n = 0
    period_days = { 'DAILY' => 1, 'WEEKLY' => 7, 'MONTHLY' => 31, 'YEARLY' => 366 }[freq]
    gap = lo - event.length - to_epoch(event.start, event.zone)
    n = [gap / (period_days * DAY * interval) - 1, 0].max if count < 1 && period_days && gap.positive?

    starts = []
    made = 0
    20_000.times do
      case freq
      when 'DAILY'
        period = first + n * interval
        days = [period].select do |d|
          (weekdays.empty? || weekdays.any? { |_, wday| wday == d.wday }) &&
            (months.empty? || months.include?(d.month)) && (month_days.empty? || month_days.include?(d.day))
        end
      when 'WEEKLY'
        period = first - (first.wday - week_start) % 7 + 7 * n * interval
        offsets = weekdays.empty? ? [(first.wday - week_start) % 7] : weekdays.map { |_, wday| (wday - week_start) % 7 }
        days = offsets.sort.map { |o| period + o }.select { |d| months.empty? || months.include?(d.month) }
      when 'MONTHLY'
        period = Date.new(first.year, first.month, 1) >> n * interval
        days = months.empty? || months.include?(period.month) ? days_in_month(period, weekdays, month_days, first.day) : []
      when 'YEARLY'
        period = Date.new(first.year + n * interval, 1, 1)
        # BYDAY without BYMONTH is taken within the start's month, not the whole year
        days = (months.empty? ? [first.month] : months).flat_map do |month|
          days_in_month(Date.new(period.year, month, 1), weekdays, month_days, first.day)
        end.sort
      else
        return []
      end

      set_positions(days, positions).each do |day|
        next if day < first

        t = to_epoch(wall[day], event.zone)
        return starts if last && t > last

        made += 1
        starts << t if t + event.length >= lo && t <= hi
        return starts if (count.positive? && made >= count) || t > hi
      end
      return starts if to_epoch(wall[period], event.zone) > hi

      n += 1
    end
    starts
  end

  # UNTIL in seconds since 1970; a date includes that whole day
  def rule_until(value, zone)
    return unless value

    time, until_zone = parse_time(value, {}, zone || :utc)
    until_zone ? to_epoch(time, until_zone) : to_epoch(time, zone || :utc) + DAY - 1
  end

  # 'MO,3FR,-1SU' -> [[0, 1], [3, 5], [-1, 0]]: the position in the month (0: every one) and the Date#wday
  def by_day(value)
    value.to_s.split(',').map { |d| [$1.to_i, WEEKDAYS.index($2)] if d =~ /\A([+-]?\d+)?(SU|MO|TU|WE|TH|FR|SA)\z/ }.compact
  end

  def numbers(value)
    value.to_s.split(',').grep(/\A[+-]?\d+\z/).map(&:to_i)
  end

  # The days of a month that BYMONTHDAY and BYDAY pick, or the start's day of the month without them
  def days_in_month(month, weekdays, month_days, start_day)
    last = Date.new(month.year, month.month, -1).day
    days = nil
    unless month_days.empty?
      days = month_days.map { |d| d.positive? ? d : last + 1 + d }.select { |d| d.between?(1, last) }
    end
    unless weekdays.empty?
      hits = weekdays.flat_map do |pos, wday|
        same = (1..last).select { |d| (month + d - 1).wday == wday }
        pos.zero? ? same : [same[pos.positive? ? pos - 1 : pos]].compact
      end
      days = days ? days & hits : hits
    end
    days ||= start_day <= last ? [start_day] : []
    days.uniq.sort.map { |d| month + d - 1 }
  end

  # BYSETPOS: 1 is the first of a period's days, -1 the last
  def set_positions(days, positions)
    return days if positions.empty?

    positions.map { |p| days[p.positive? ? p - 1 : p] unless p.zero? }.compact.uniq.sort
  end

  # [start, end, all-day, title, location, description] of every event that runs or starts between lo and hi
  def events(ics, lo, hi, with_all_day)
    list = parse(ics)
    # An event with a RECURRENCE-ID replaces that one occurrence of the repeating event with the same UID
    moved = list.select(&:recurrence_id).map { |e| [e.uid, e.recurrence_id] }.to_set
    found = []
    list.each do |event|
      next if event.cancelled || (event.all_day? && !with_all_day)

      slack = event.all_day? ? ALLDAY_SLACK : 0
      repeating = event.rule && !event.recurrence_id
      begin
        starts = repeating ? occurrences(event, lo - slack, hi) : [to_epoch(event.start, event.zone)]
      rescue ArgumentError, RangeError
        next # one event with a broken rule doesn't take the calendar down
      end
      starts.each do |start|
        next if repeating && (event.exdates.include?(start) || moved.include?([event.uid, start]))

        finish = start + event.length
        next if start > hi || finish + slack < lo

        found << [start, finish, event.all_day? ? 1 : 0, event.title, event.location, event.description]
      end
    end
    # By start, all-day first, then by end; the index keeps the sort stable
    found.sort_by.with_index { |e, i| [e[0], -e[2], e[1], i] }
  end

  # --- Google

  def fetch(url)
    test_feed = ENV['ICAL_TEST_FEED'].to_s
    return [200, File.read(test_feed, encoding: 'UTF-8')] unless test_feed.empty?

    uri = URI(url)
    5.times do
      Net::HTTP.start(uri.host, uri.port, use_ssl: true, open_timeout: TIMEOUT, read_timeout: TIMEOUT) do |http|
        http.request_get(uri, 'User-Agent' => 'CalendarGBProxy/1.0', 'Accept' => 'text/calendar') do |response|
          case response
          when Net::HTTPSuccess
            body = String.new
            response.read_body do |chunk|
              body << chunk
              return [413, ''] if body.bytesize > MAX_BYTES
            end
            return [200, body.force_encoding(Encoding::UTF_8).scrub]
          when Net::HTTPRedirection
            uri = URI.join(uri.to_s, response['location'])
            # Google sends an address it does not know to a login page, which is not a calendar
            return [404, ''] unless uri.to_s.match?(CALENDAR_URL)
          when Net::HTTPBadRequest, Net::HTTPUnauthorized, Net::HTTPForbidden, Net::HTTPNotFound, Net::HTTPGone
            return [404, '']
          else
            return [502, '']
          end
        end
      end
    end
    [502, '']
  rescue Net::OpenTimeout, Net::ReadTimeout
    [504, '']
  rescue StandardError
    [502, '']
  end

  # holidays.json lives next to this file or one folder up
  def holiday_url(country, language)
    path = [__dir__, File.dirname(__dir__)].map { |dir| File.join(dir, 'holidays.json') }.find { |p| File.file?(p) }
    return unless path

    table = JSON.parse(File.read(path, encoding: 'UTF-8'))
    code, own_country = table['languages'].fetch(language.to_i.to_s, %w[en usa])
    countries = table['countries']
    n = country.to_i
    format(HOLIDAY_URL, code, n.between?(1, countries.size) ? countries[n - 1] : own_country)
  end

  # Observances (Black Friday, the clock change) have a second line in their description, public holidays don't
  def without_observances(ics)
    ics.gsub(/\r?\n[ \t]/, '').split(/(?=BEGIN:VEVENT)/).reject { |part| part =~ /^DESCRIPTION[^:\n]*:.*\\n/ }.join
  end

  # --- The answer

  # The events that fit in size bytes and the start of the first one left out (0 when all fit). The first few
  # always go, without their description when that helps. Events with the same start stay on one page.
  def page(events, size)
    taken = []
    used = 16
    events.each_with_index do |event, i|
      bytes = JSON.generate(event).bytesize + 1
      if used + bytes > size
        return [taken, event[0]] if i >= ALWAYS_SENT && event[0] != taken.last[0]

        if i < ALWAYS_SENT
          event = event[0, 5] + ['']
          bytes = JSON.generate(event).bytesize + 1
        end
      end
      taken << event
      used += bytes
    end
    [taken, 0]
  end

  def answer(query)
    secret = ENV['PROXY_SECRET'].to_s
    return error(403) unless secret.empty? || query['t'] == secret

    now = Time.now.to_i
    from = integer(query['s']) || now
    to = integer(query['e']) || now + 366 * DAY
    size = ((integer(query['mem']) || 15_000) / 5).clamp(700, 7000)
    holidays = query.key?('hd')

    if holidays
      url = holiday_url(query['hd'], query['l'])
      return error(404) unless url
    else
      url = query['u'].to_s.strip
      return error(400) unless url.match?(CALENDAR_URL)
    end

    status, ics = fetch(url)
    status = 422 if status == 200 && !ics[0, 2000].upcase.include?('BEGIN:VCALENDAR')
    return error(status) unless status == 200

    ics = without_observances(ics) if holidays
    begin
      list = events(ics, from, to, holidays || query['a'] != '0')
    rescue StandardError
      return error(422)
    end

    list = if query['c'] == '1'
             list.select { |e| e[0] >= from && e[0] < to }
           else
             list.select { |e| e[0] < to && e[1] + (e[2] == 1 ? ALLDAY_SLACK : 0) > from }
           end
    taken, next_start = page(list, size)
    [200, JSON.generate(e: taken, x: next_start)]
  end

  def error(status)
    [status, %({"err":#{status}})]
  end

  def integer(value)
    value.to_i if value.to_s.match?(/\A-?\d+\z/)
  end

  # --- The server

  def serve(client)
    request_line = client.gets("\n", 65_536)
    return unless request_line

    # The headers are not used, but are read so closing the connection does not reset it before the answer arrives
    loop do
      header = client.gets("\n", 65_536)
      break if header.nil? || header.strip.empty?
    end
    method, target = request_line.split
    status, body = method == 'GET' && target ? answer(parse_query(target)) : error(501)
    client.write("HTTP/1.0 #{status} #{STATUS_TEXT[status]}\r\n" \
                 "Content-Type: application/json; charset=utf-8\r\n" \
                 "Cache-Control: no-store\r\n" \
                 "Content-Length: #{body.bytesize}\r\n\r\n#{body}")
  end

  def parse_query(target)
    URI.decode_www_form(target[/\?([^#]*)/, 1].to_s).to_h
  rescue ArgumentError
    {}
  end
end

if $PROGRAM_NAME == __FILE__
  port = Integer(ENV.fetch('PORT', '8080'))
  server = TCPServer.new('0.0.0.0', port)
  warn "Calendar - GB proxy on port #{port}"
  trap('INT') { exit }
  loop do
    Thread.new(server.accept) do |client|
      CalendarProxy.serve(client)
    rescue StandardError
      nil # nothing is logged: a request holds the secret calendar address
    ensure
      client.close
    end
  end
end
