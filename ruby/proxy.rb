#!/usr/bin/env ruby
# Calendar - GB: your own proxy, in Ruby (2.6 or newer, standard library only, a Unix-like system).
#
#     ruby proxy.rb            listens on port 8080 (PORT=... for another one)
#
# The watch asks this script for a part of a Google Calendar, the script fetches the calendar's secret
# iCal address from Google and answers with the events as a small piece of JSON. See ../PROTOCOL.md.
# This is a port of ../python/proxy.py, which is the reference: the functions have the same names.
#
# Settings (environment variables, all optional):
#     PORT            the port to listen on (8080)
#     PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
#     ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)

require 'date'
require 'json'
require 'net/http'
require 'socket'
require 'uri'

# Everything in one module, so no name clashes with Ruby's own methods
module CalendarProxy
  module_function

  TIMEOUT = 8                     # seconds to wait for Google
  MAX_BYTES = 8 * 1024 * 1024     # a bigger calendar is refused (413)
  BYTES_MIN = 700                 # the size of an answer
  BYTES_MAX = 7000
  BYTES_DEFAULT = 3000
  MEM_SHARE = 5                   # an answer may take 1/5 of the watch's free memory (mem)
  FIRST = 3                       # the first events always go, without their description when it is tight
  TEXT_MAX = 40                   # title / location characters
  DESC_MAX = 80                   # description characters
  ALLDAY_SLACK = 14 * 3600        # an all-day event still runs somewhere on earth this long after its UTC end
  DAY = 86400

  # Only Google's own calendar addresses are ever fetched
  URL = %r{\Ahttps://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics\z}
  HOLIDAY = 'https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics'
  WD = { 'MO' => 0, 'TU' => 1, 'WE' => 2, 'TH' => 3, 'FR' => 4, 'SA' => 5, 'SU' => 6 }

  # The characters Python counts as white space (str.split, str.strip, \s)
  SPACES = '\t\n\v\f\r\x1c-\x1f \u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000'
  SPACE = /[#{SPACES}]/
  WORD = /[^#{SPACES}]+/

  # Where Python's zoneinfo looks for zone files
  ZONE_DIRS = ['/usr/share/zoneinfo', '/usr/lib/zoneinfo', '/usr/share/lib/zoneinfo', '/etc/zoneinfo']
  UTC = :utc                      # a time in UTC; nil as zone means an all-day date
  TZ_LOCK = Mutex.new             # ENV['TZ'] is changed for a moment to read a zone: one thread at a time

  # v as a whole number, nil when it is not one (as Python's int(): spaces around and _ between digits are fine).
  def integer(v)
    Integer(v.to_s, 10)
  rescue ArgumentError, TypeError
    nil
  end

  # v as a whole number between lo and hi, default when it is not a number.
  def clamp(v, lo, hi, default)
    n = integer(v)
    n.nil? ? default : [lo, [hi, n].min].max
  end

  # s without white space at both ends (as Python's str.strip()).
  def strip(s)
    s.sub(/\A#{SPACE}+/, '').sub(/#{SPACE}+\z/, '')
  end

  # --- iCal text -> events ---------------------------------------------------------------------------

  # Content lines: a line starting with a space or tab continues the one before.
  def unfold(text)
    out = []
    text.gsub("\r\n", "\n").tr("\r", "\n").split("\n", -1).each do |line|
      if (line.start_with?(' ') || line.start_with?("\t")) && !out.empty?
        out[-1] += line[1..-1]
      elsif !line.empty?
        out << line
      end
    end
    out
  end

  # 'DTSTART;TZID=Europe/Amsterdam:2026...' -> ['DTSTART', {'TZID' => 'Europe/Amsterdam'}, '2026...'].
  def split_line(line)
    quoted = false
    colon = nil
    line.each_char.with_index do |ch, i|
      if ch == '"'
        quoted = !quoted
      elsif ch == ':' && !quoted
        colon = i
        break
      end
    end
    return [line.upcase, {}, ''] if colon.nil?
    head = line[0...colon]
    value = line[colon + 1..-1]
    parts = head.split(';', -1)
    params = {}
    parts[1..-1].each do |p|
      k, _, v = p.partition('=')
      params[k.upcase] = v.sub(/\A"+/, '').sub(/"+\z/, '')
    end
    [parts[0].upcase, params, value]
  end

  # Unescape and flatten a TEXT value, cut to n characters.
  def text(v, n = TEXT_MAX)
    v = v.gsub(/\\([nN,;\\])/) { 'nN'.include?(Regexp.last_match(1)) ? ' ' : Regexp.last_match(1) }
    v = v.scan(WORD).join(' ')
    v.length <= n ? v : v[0, n - 2].sub(/ +\z/, '') + '..'
  end

  # A description as plain text: Google sends HTML for events made on the web.
  def plain(v)
    v = v.gsub(%r{<br#{SPACE}*/?>|</p>|</li>|</div>}i, "\n")
    v = v.gsub(/<[^>]{0,300}>/, '')
    html_unescape(v).tr("\u00a0", ' ')
  end

  # The zone file for an IANA zone name, default when there is none (as Python's ZoneInfo).
  def zone(name, default)
    return default if name.nil? || name.empty?
    # Python refuses absolute paths and names with empty, '.' or '..' parts
    return default if name.start_with?('/') || name.split('/', -1).any? { |p| ['', '.', '..'].include?(p) }
    ZONE_DIRS.each do |dir|
      path = File.join(dir, name)
      next unless File.file?(path)
      # A zone file starts with 'TZif'; the folder also holds other files (zone.tab, ...)
      return File.binread(path, 4) == 'TZif' ? path : default
    end
    default
  rescue SystemCallError, ArgumentError
    default
  end

  # A date as Python's datetime.date: proleptic Gregorian, years 1 to 9999, else an error.
  def date(y, m, d)
    raise ArgumentError, 'date out of range' unless y.between?(1, 9999) && Date.valid_date?(y, m, d, Date::GREGORIAN)
    Date.new(y, m, d, Date::GREGORIAN)
  end

  # day moved by n days, an error outside the years 1 to 9999 (as Python's date + timedelta).
  def add_days(day, n)
    out = day + n
    raise RangeError, 'date out of range' unless out.year.between?(1, 9999)
    out
  end

  # The number of days in month m of year y.
  def month_length(y, m)
    raise ArgumentError, 'bad month' unless m.between?(1, 12)
    Date.new(y, m, -1, Date::GREGORIAN).day
  end

  # Monday 0 .. Sunday 6 (as Python's weekday()).
  def weekday(day)
    day.cwday - 1
  end

  # A naive date and time: the wall clock, held in a UTC Time (as Python's naive datetime).
  def combine(day, tod)
    Time.utc(day.year, day.month, day.day, tod[0], tod[1], tod[2])
  end

  # The day of a naive date and time.
  def day_of(d)
    Date.new(d.year, d.month, d.day, Date::GREGORIAN)
  end

  # The time of day of a naive date and time.
  def time_of(d)
    [d.hour, d.min, d.sec]
  end

  # Python's strptime('%Y%m%d') and ('%Y%m%dT%H%M%S'): the same patterns; the whole text has to be used.
  DATE_FORMAT = /\A(\d\d\d\d)(1[0-2]|0[1-9]|[1-9])(3[01]|[12]\d|0[1-9]|[1-9]| [1-9])/i
  DATE_TIME_FORMAT = /\A(\d\d\d\d)(1[0-2]|0[1-9]|[1-9])(3[01]|[12]\d|0[1-9]|[1-9]| [1-9])T(2[0-3]|[0-1]\d|\d)([0-5]\d|\d)(6[0-1]|[0-5]\d|\d)/i

  # A naive date and time from text in one of the formats above, an error when it is not one.
  def strptime(s, format)
    m = format.match(s)
    raise ArgumentError, 'bad date' if m.nil? || m.end(0) != s.length
    n = m.captures.map(&:to_i)
    day = date(n[0], n[1], n[2])
    raise ArgumentError, 'bad second' if n[5] && n[5] > 59
    combine(day, [n[3] || 0, n[4] || 0, n[5] || 0])
  end

  # A DATE or DATE-TIME -> [naive local time, zone or nil for all-day]. UTC times get zone UTC.
  def time_when(params, value, default_tz)
    value = strip(value)
    return [strptime(value[0, 8], DATE_FORMAT), nil] if params['VALUE'] == 'DATE' || value.length == 8
    d = strptime(value[0, 15], DATE_TIME_FORMAT)
    return [d, UTC] if value.end_with?('Z')
    [d, zone(params['TZID'], default_tz)]
  end

  # Naive local time in zone tz -> epoch seconds. All-day (tz nil): as UTC.
  def epoch(d, tz)
    return d.to_i if tz.nil? || tz == UTC
    local_epoch(d.to_i, tz)
  end

  # The epoch of a wall-clock time (given as seconds, as if it were UTC) in a zone file. In the hour that is
  # skipped in spring or repeated in autumn the offset from before the change is used (as Python's fold=0).
  def local_epoch(wall, path)
    TZ_LOCK.synchronize do
      old = ENV['TZ']
      begin
        ENV['TZ'] = ':' + path
        before = wall - Time.at(wall - DAY).utc_offset   # the offset a day earlier
        after = wall - Time.at(wall + DAY).utc_offset    # the offset a day later
        if Time.at(before).utc_offset == wall - before
          before
        elsif Time.at(after).utc_offset == wall - after
          after
        else
          before                                         # in the skipped hour
        end
      ensure
        ENV['TZ'] = old
      end
    end
  end

  # -> [events, calendar zone]. An event: a Hash with start, end (naive), tz, uid, rrule, exdates, rid, title, loc.
  def parse(ics)
    lines = unfold(ics)
    cal_tz = UTC
    lines.each do |ln|
      if ln.upcase.start_with?('X-WR-TIMEZONE:')
        cal_tz = zone(strip(ln.split(':', 2)[1]), UTC)
        break
      end
    end
    events = []
    ev = nil
    lines.each do |ln|
      name, params, value = split_line(ln)
      if name == 'BEGIN'
        if value.upcase == 'VEVENT' && ev.nil?
          ev = { raw: [], depth: 0 }
        elsif ev
          ev[:depth] += 1 # VALARM inside
        end
        next
      end
      if name == 'END'
        if ev
          if ev[:depth] > 0
            ev[:depth] -= 1
          elsif value.upcase == 'VEVENT'
            e = parse_event(ev[:raw], cal_tz)
            events << e if e
            ev = nil
          end
        end
        next
      end
      ev[:raw] << [name, params, value] if ev && ev[:depth] == 0
    end
    [events, cal_tz]
  end

  # One VEVENT's lines -> the event, nil when it has no usable start (Python: _event).
  def parse_event(raw, cal_tz)
    e = { uid: '', rrule: nil, exdates: {}, rid: nil, title: '', loc: '', desc: '', end: nil, dur: nil }
    start = nil
    begin
      raw.each do |name, params, value|
        case name
        when 'DTSTART' then start = time_when(params, value, cal_tz)
        when 'DTEND' then e[:end] = time_when(params, value, cal_tz)
        when 'DURATION' then e[:dur] = duration(value)
        when 'UID' then e[:uid] = value
        when 'RRULE'
          parts = value.upcase.split(';', -1).select { |p| p.include?('=') }
          e[:rrule] = parts.map { |p| p.split('=', 2) }.to_h
        when 'EXDATE'
          value.split(',', -1).each do |v|
            d, tz = time_when(params, v, cal_tz)
            e[:exdates][epoch(d, tz)] = true
          end
        when 'RECURRENCE-ID'
          d, tz = time_when(params, value, cal_tz)
          e[:rid] = epoch(d, tz)
        when 'SUMMARY' then e[:title] = text(value)
        when 'LOCATION' then e[:loc] = text(value)
        when 'DESCRIPTION' then e[:desc] = text(plain(value), DESC_MAX)
        when 'STATUS' then e[:cancelled] = true if value.upcase == 'CANCELLED'
        end
      end
    rescue ArgumentError, RangeError
      return nil
    end
    return nil if start.nil?
    e[:start], e[:tz] = start
    # Length in seconds: wall clock for local times (a 9-10 meeting stays 9-10 across a clock change)
    e[:len] = if e[:end]
                if e[:end][1].nil? || e[:tz].nil?
                  e[:end][0].to_i - e[:start].to_i
                else
                  epoch(*e[:end]) - epoch(e[:start], e[:tz])
                end
              elsif e[:dur]
                e[:dur]
              else
                e[:tz].nil? ? 86400 : 0
              end
    e[:len] = 0 if e[:len] < 0
    e
  end

  # A DURATION value (P1DT2H, PT30M, P1W) in seconds, 0 when it is not one.
  def duration(v)
    m = /\A([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?\z/.match(strip(v).upcase)
    return 0 if m.nil?
    w, d, h, mi, s = m.captures[1..-1].map(&:to_i)
    (w * 7 + d) * 86400 + h * 3600 + mi * 60 + s
  end

  # --- Repeating events ------------------------------------------------------------------------------

  # BYDAY -> [[position or 0, weekday]], e.g. '3FR' -> [3, 4].
  def byday_list(rule)
    out = []
    rule.fetch('BYDAY', '').split(',', -1).each do |p|
      m = /\A([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)\z/.match(p)
      out << [m[1] ? m[1].to_i : 0, WD[m[2]]] if m
    end
    out
  end

  # A list of whole numbers from the rule (BYMONTHDAY, BYMONTH, BYSETPOS); what is not a number is skipped.
  def ints(rule, key)
    rule.fetch(key, '').split(',', -1).map { |p| integer(p) }.compact
  end

  # Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted.
  def month_days(y, m, byday, bymonthday, start_day)
    last = month_length(y, m)
    days = nil
    unless bymonthday.empty?
      days = bymonthday.map { |d| d > 0 ? d : last + 1 + d }.select { |d| d >= 1 && d <= last }.uniq
    end
    unless byday.empty?
      hit = []
      byday.each do |pos, wd|
        same = (1..last).select { |d| weekday(date(y, m, d)) == wd }
        if pos == 0
          hit.concat(same)
        elsif pos >= -same.length && pos <= same.length
          hit << (pos > 0 ? same[pos - 1] : same[pos])
        end
      end
      hit.uniq!
      days = days.nil? ? hit : days & hit
    end
    days = start_day <= last ? [start_day] : [] if days.nil?
    days.sort
  end

  # The items BYSETPOS picks (1 the first, -1 the last), all items without BYSETPOS.
  def setpos(items, rule)
    pos = ints(rule, 'BYSETPOS')
    return items if pos.empty?
    out = []
    pos.each do |p|
      if p >= 1 && p <= items.length
        out << items[p - 1]
      elsif p >= -items.length && p <= -1
        out << items[p]
      end
    end
    out.uniq.sort
  end

  # Start times (naive, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch).
  def occurrences(e, lo, hi)
    rule = e[:rrule]
    start = e[:start]
    tz = e[:tz]
    freq = rule['FREQ']
    interval = [1, clamp(rule['INTERVAL'], 1, 10000, 1)].max
    count = clamp(rule['COUNT'], 1, 100000, 0)
    until_t = nil
    if rule['UNTIL'] && !rule['UNTIL'].empty?
      begin
        d, utz = time_when({}, rule['UNTIL'], tz || UTC)
        # A date-only UNTIL includes that whole day
        until_t = epoch(d, utz || tz || UTC) + (utz.nil? ? 86399 : 0)
      rescue ArgumentError
        until_t = nil
      end
    end
    byday = byday_list(rule)
    bymonthday = ints(rule, 'BYMONTHDAY')
    bymonth = ints(rule, 'BYMONTH')
    wkst = WD.fetch(rule.fetch('WKST', 'MO'), 0)
    tod = time_of(start)
    out = []
    made = 0
    steps = 0

    # One candidate date: false when the rule is over.
    emit = lambda do |day|
      d = combine(day, tod)
      return true if d < start
      t = epoch(d, tz)
      return false if until_t && t > until_t
      made += 1
      out << d if t + e[:len] >= lo && t <= hi
      return false if count > 0 && made >= count
      t <= hi
    end

    day0 = day_of(start)
    # Without COUNT the past can be skipped: jump whole periods to just before lo
    skip = 0
    if count == 0
      gap = lo - e[:len] - epoch(start, tz)
      if gap > 0
        per = { 'DAILY' => 86400, 'WEEKLY' => 7 * 86400, 'MONTHLY' => 31 * 86400, 'YEARLY' => 366 * 86400 }.fetch(freq, 0)
        skip = [0, gap / (per * interval) - 1].max if per > 0
      end
    end
    n = skip
    while steps < 20000
      steps += 1
      case freq
      when 'DAILY'
        day = add_days(day0, n * interval)
        ok = (byday.empty? || byday.map { |_, w| w }.include?(weekday(day))) &&
             (bymonth.empty? || bymonth.include?(day.month)) &&
             (bymonthday.empty? || bymonthday.include?(day.day))
        break if ok && !emit.call(day)
        break if !ok && epoch(combine(day, tod), tz) > hi
      when 'WEEKLY'
        week = add_days(add_days(day0, -((weekday(day0) - wkst) % 7)), 7 * n * interval)
        wds = byday.empty? ? [(weekday(day0) - wkst) % 7] : byday.map { |_, w| (w - wkst) % 7 }.sort
        days = wds.map { |w| add_days(week, w) }
        days = days.select { |d| bymonth.empty? || bymonth.include?(d.month) }
        break unless setpos(days, rule).all? { |d| emit.call(d) }
        break if epoch(combine(week, tod), tz) > hi
      when 'MONTHLY'
        y, m = (day0.year * 12 + day0.month - 1 + n * interval).divmod(12)
        m += 1
        days = if !bymonth.empty? && !bymonth.include?(m)
                 []
               else
                 month_days(y, m, byday, bymonthday, day0.day).map { |d| date(y, m, d) }
               end
        break unless setpos(days, rule).all? { |d| emit.call(d) }
        break if epoch(combine(date(y, m, 1), [0, 0, 0]), tz) > hi
      when 'YEARLY'
        y = day0.year + n * interval
        break if y > 9000
        days = []
        (bymonth.empty? ? [day0.month] : bymonth).each do |m|
          if !byday.empty? || !bymonthday.empty? || !bymonth.empty?
            # BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
            days.concat(month_days(y, m, byday, bymonthday, day0.day).map { |d| date(y, m, d) })
          elsif day0.day <= month_length(y, m)
            days << date(y, m, day0.day)
          end
        end
        break unless setpos(days.sort, rule).all? { |d| emit.call(d) }
        break if epoch(combine(date(y, 1, 1), [0, 0, 0]), tz) > hi
      else
        break
      end
      n += 1
    end
    out
  end

  # True for an event with a rule that repeats it (an RRULE without any NAME=VALUE counts as none).
  def repeats?(e)
    !e[:rrule].nil? && !e[:rrule].empty?
  end

  # All events that run or start between lo and hi (epoch), by start.
  def events(ics, lo, hi, allday)
    evs, = parse(ics)
    # Changed single occurrences replace the one the rule gives: [uid, original start]
    moved = {}
    evs.each { |e| moved[[e[:uid], e[:rid]]] = true unless e[:rid].nil? }
    out = []
    evs.each do |e|
      ad = e[:tz].nil?
      next if (ad && !allday) || e[:cancelled]
      slack = ad ? ALLDAY_SLACK : 0
      rule = repeats?(e) && e[:rid].nil?
      starts = rule ? occurrences(e, lo - slack, hi) : [e[:start]]
      starts.each do |s|
        t = epoch(s, e[:tz])
        next if rule && (e[:exdates][t] || moved[[e[:uid], t]])
        finish = t + e[:len]
        next if t > hi || finish + slack <= lo
        out << [t, finish, ad ? 1 : 0, e[:title], e[:loc], e[:desc]]
      end
    end
    # By start, all-day first, then by end; the index keeps the sort stable, as Python's
    out.each_with_index.sort_by { |x, i| [x[0], -x[2], x[1], i] }.map(&:first)
  end

  # --- Fetching --------------------------------------------------------------------------------------

  # -> [status, text]: 200 and the calendar, or the status for the watch (404 address refused,
  # 413 too big, 502 Google down, 504 too slow).
  def fetch(url)
    test = ENV['ICAL_TEST_FEED']
    if test && !test.empty?
      # Read as Python's text mode does: line ends become "\n"
      return [200, File.read(test, encoding: 'UTF-8').gsub(/\r\n?/, "\n")]
    end
    uri = URI(url)
    11.times do # the first request and at most 10 redirects, as Python's urllib
      req = Net::HTTP::Get.new(uri)
      req['User-Agent'] = 'CalendarGBProxy/1.0'
      req['Accept'] = 'text/calendar'
      req['Accept-Encoding'] = 'identity'
      http = Net::HTTP.new(uri.host, uri.port)
      http.use_ssl = uri.scheme == 'https'
      http.open_timeout = TIMEOUT
      http.read_timeout = TIMEOUT
      result = http.start do
        http.request(req) do |res|
          code = res.code.to_i
          if [301, 302, 303, 307, 308].include?(code) && res['location']
            # Followed only to Google's calendar addresses: anywhere else (a login page) is not a calendar
            uri = URI.join(uri.to_s, res['location'])
            break URL.match?(uri.to_s) ? :redirect : [404, '']
          end
          break [[400, 401, 403, 404, 410].include?(code) ? 404 : 502, ''] unless code.between?(200, 299)
          data = String.new(encoding: Encoding::BINARY)
          res.read_body do |chunk|
            data << chunk
            break if data.bytesize > MAX_BYTES
          end
          break [413, ''] if data.bytesize > MAX_BYTES
          break [200, data.force_encoding(Encoding::UTF_8).scrub("\ufffd")]
        end
      end
      return result unless result == :redirect
    end
    [502, ''] # too many redirects
  rescue Net::ReadTimeout
    [504, '']
  rescue StandardError
    [502, '']
  end

  # --- Holidays --------------------------------------------------------------------------------------

  # The address of Google's public holiday calendar for the app's country and language numbers, nil
  # without holidays.json (next to this script or one folder up).
  def holiday_url(country, lang)
    here = File.dirname(File.expand_path(__FILE__))
    [File.join(here, 'holidays.json'), File.join(here, '..', 'holidays.json')].each do |path|
      next unless File.exist?(path)
      table = JSON.parse(File.read(path, encoding: 'UTF-8'))
      code, own = table['languages'].fetch(clamp(lang, 0, 1 << 30, 0).to_s, %w[en usa])
      c = clamp(country, 0, table['countries'].length, 0)
      return format(HOLIDAY, code, c > 0 ? table['countries'][c - 1] : own)
    end
    nil
  end

  # The holiday calendar without its observances (Black Friday, the clock change): their description
  # has a second line, a public holiday's has one.
  def no_observances(ics)
    parts = ics.gsub(/\r?\n[ \t]/, '').split(/(?=BEGIN:VEVENT)/)
    parts.reject { |x| x =~ /^DESCRIPTION[^:\n]*:.*\\n/ }.join
  end

  # --- One request -----------------------------------------------------------------------------------

  # -> [the first events that fit in size bytes of JSON, the start of the first one left out or 0].
  # The first FIRST always go, without description when that helps. Events with the same start stay
  # together, so the next page can go on from that start.
  def trim(ev, size)
    out = []
    used = 16
    ev.each_with_index do |e, i|
      b = to_json(e).bytesize + 1
      if used + b > size
        return [out, e[0]] if i >= FIRST && e[0] != out[-1][0]
        if i < FIRST
          e = e[0, 5] + ['']
          b = to_json(e).bytesize + 1
        end
      end
      out << e
      used += b
    end
    [out, 0]
  end

  JSON_ESCAPES = { '"' => '\"', '\\' => '\\\\', "\n" => '\n', "\r" => '\r', "\t" => '\t', "\b" => '\b', "\f" => '\f' }

  # Compact JSON, UTF-8 not escaped: the same text as Python's json.dumps(v, ensure_ascii=False, separators=(",", ":")).
  def to_json(v)
    case v
    when Integer then v.to_s
    when String then '"' + v.gsub(/["\\\x00-\x1f]/) { |c| JSON_ESCAPES[c] || format('\\u%04x', c.ord) } + '"'
    when Array then '[' + v.map { |x| to_json(x) }.join(',') + ']'
    when Hash then '{' + v.map { |k, x| to_json(k.to_s) + ':' + to_json(x) }.join(',') + '}'
    end
  end

  # One request (q: the query as a Hash) -> [status, body].
  def answer(q)
    secret = ENV.fetch('PROXY_SECRET', '').dup.force_encoding(Encoding::UTF_8)
    return [403, '{"err":403}'] if !secret.empty? && q.fetch('t', '') != secret
    now = Time.now.to_i
    start = clamp(q['s'], 0, 1 << 40, now)
    finish = clamp(q['e'], 0, 1 << 40, now + 366 * DAY)
    follow_up = q['c'] == '1'
    allday = q.fetch('a', '1') != '0'
    size = clamp(q['mem'], 0, 1 << 30, BYTES_DEFAULT * MEM_SHARE) / MEM_SHARE
    size = [BYTES_MIN, [BYTES_MAX, size].min].max

    if q.key?('hd')
      url = holiday_url(q['hd'], q['l'])
      allday = true
      return [404, '{"err":404}'] if url.nil?
    else
      url = strip(q.fetch('u', ''))
      return [400, '{"err":400}'] if !URL.match?(url) || url.length >= 400
    end

    status, ics = fetch(url)
    status = 422 if status == 200 && !ics[0, 2000].upcase.include?('BEGIN:VCALENDAR')
    return [status, to_json('err' => status)] if status != 200
    ics = no_observances(ics) if q.key?('hd')
    begin
      ev = events(ics, start, finish, allday)
    rescue StandardError
      return [422, '{"err":422}']
    end
    # A first page: what runs at start or begins after it. A follow-up page: what begins from start on
    ev = if follow_up
           ev.select { |e| start <= e[0] && e[0] < finish }
         else
           ev.select { |e| e[0] < finish && e[1] + (e[2] == 1 ? ALLDAY_SLACK : 0) > start }
         end
    part, nxt = trim(ev, size)
    [200, to_json('e' => part, 'x' => nxt)]
  end

  # --- HTML character references in descriptions -----------------------------------------------------

  # The Latin-1 names, for the characters 160 to 255; they also work without the ';' (as in Python's html).
  LATIN1 = %w[nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr
              deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest
              Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml
              ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig
              agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml
              eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml]
  LEGACY = LATIN1.each_with_index.map { |name, i| [name, (160 + i).chr(Encoding::UTF_8)] }.to_h.merge(
    'amp' => '&', 'AMP' => '&', 'lt' => '<', 'LT' => '<', 'gt' => '>', 'GT' => '>',
    'quot' => '"', 'QUOT' => '"', 'COPY' => "\u00a9", 'REG' => "\u00ae"
  )
  # Names that need the ';'. Python knows all 2231 names of HTML5; these are the ones seen in calendars.
  NAMED = LEGACY.merge(
    'apos' => "'", 'ndash' => "\u2013", 'mdash' => "\u2014", 'hellip' => "\u2026", 'lsquo' => "\u2018",
    'rsquo' => "\u2019", 'sbquo' => "\u201a", 'ldquo' => "\u201c", 'rdquo' => "\u201d", 'bdquo' => "\u201e",
    'euro' => "\u20ac", 'trade' => "\u2122", 'bull' => "\u2022", 'dagger' => "\u2020", 'Dagger' => "\u2021",
    'permil' => "\u2030", 'lsaquo' => "\u2039", 'rsaquo' => "\u203a", 'ensp' => "\u2002", 'emsp' => "\u2003",
    'thinsp' => "\u2009", 'zwnj' => "\u200c", 'zwj' => "\u200d", 'lrm' => "\u200e", 'rlm' => "\u200f",
    'OElig' => "\u0152", 'oelig' => "\u0153", 'Scaron' => "\u0160", 'scaron' => "\u0161", 'Yuml' => "\u0178",
    'fnof' => "\u0192", 'circ' => "\u02c6", 'tilde' => "\u02dc", 'prime' => "\u2032", 'Prime' => "\u2033",
    'larr' => "\u2190", 'uarr' => "\u2191", 'rarr' => "\u2192", 'darr' => "\u2193", 'harr' => "\u2194",
    'minus' => "\u2212", 'hearts' => "\u2665"
  )
  # Numbers that HTML reads as Windows-1252 (128-159), or replaces (0, 13)
  CHARREF_FIX = {
    0x00 => 0xfffd, 0x0d => 0x0d, 0x80 => 0x20ac, 0x81 => 0x81, 0x82 => 0x201a, 0x83 => 0x0192, 0x84 => 0x201e,
    0x85 => 0x2026, 0x86 => 0x2020, 0x87 => 0x2021, 0x88 => 0x02c6, 0x89 => 0x2030, 0x8a => 0x0160,
    0x8b => 0x2039, 0x8c => 0x0152, 0x8d => 0x8d, 0x8e => 0x017d, 0x8f => 0x8f, 0x90 => 0x90, 0x91 => 0x2018,
    0x92 => 0x2019, 0x93 => 0x201c, 0x94 => 0x201d, 0x95 => 0x2022, 0x96 => 0x2013, 0x97 => 0x2014,
    0x98 => 0x02dc, 0x99 => 0x2122, 0x9a => 0x0161, 0x9b => 0x203a, 0x9c => 0x0153, 0x9d => 0x9d,
    0x9e => 0x017e, 0x9f => 0x0178
  }

  # The character for &#n; as Python's html.unescape: some numbers are replaced, some give nothing.
  def charref(n)
    return CHARREF_FIX[n].chr(Encoding::UTF_8) if CHARREF_FIX.key?(n)
    return "\ufffd" if n.between?(0xd800, 0xdfff) || n > 0x10ffff
    return '' if n.between?(0x01, 0x08) || n == 0x0b || n.between?(0x0e, 0x1f) || n.between?(0x7f, 0x9f) ||
                 n.between?(0xfdd0, 0xfdef) || (n & 0xfffe) == 0xfffe
    n.chr(Encoding::UTF_8)
  end

  # &amp; &#38; &#x26; -> & (Python's html.unescape, with the names above).
  def html_unescape(v)
    return v unless v.include?('&')
    v.gsub(/&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\f <&#;]{1,32};?)/) do
      s = Regexp.last_match(1)
      if s.start_with?('#x', '#X')
        charref(s[2..-1].chomp(';').to_i(16))
      elsif s.start_with?('#')
        charref(s[1..-1].chomp(';').to_i)
      elsif s.end_with?(';') && NAMED.key?(s.chomp(';'))
        NAMED[s.chomp(';')]
      elsif LEGACY.key?(s)
        LEGACY[s]
      else
        # The longest name at the start that works without ';', as '&nbspx' -> "\u00a0x"
        x = (2...s.length).reverse_each.find { |i| LEGACY.key?(s[0, i]) }
        x ? LEGACY[s[0, x]] + s[x..-1] : '&' + s
      end
    end
  end

  # --- The server ------------------------------------------------------------------------------------

  REASONS = { 200 => 'OK', 400 => 'Bad Request', 403 => 'Forbidden', 404 => 'Not Found', 413 => 'Content Too Large',
              414 => 'URI Too Long', 422 => 'Unprocessable Content', 501 => 'Not Implemented', 502 => 'Bad Gateway',
              504 => 'Gateway Timeout' }

  # Percent-decoding as Python's parse_qs: '+' is a space, %XX runs are read as UTF-8.
  def unquote(s)
    s.tr('+', ' ').gsub(/(?:%\h\h)+/) { |run| [run.delete('%')].pack('H*').force_encoding(Encoding::UTF_8).scrub("\ufffd") }
  end

  # The query of a request path as a Hash with the first value of each name; empty values are left out (as Python).
  def parse_query(path)
    query = path.split('#', 2)[0].split('?', 2)[1].to_s
    q = {}
    query.split('&').each do |pair|
      name, value = pair.split('=', 2)
      next if value.nil? || value.empty?
      name = unquote(name)
      q[name] = unquote(value) unless q.key?(name)
    end
    q
  end

  # Writes one answer and nothing else: no log, the request holds the secret calendar address.
  def respond(client, status, body)
    client.write("HTTP/1.0 #{status} #{REASONS[status]}\r\n" \
                 "Content-Type: application/json; charset=utf-8\r\n" \
                 "Cache-Control: no-store\r\n" \
                 "Content-Length: #{body.bytesize}\r\n" \
                 "Connection: close\r\n\r\n")
    client.write(body)
  end

  # Reads one request from a connection and answers it.
  def serve(client)
    line = client.gets("\n", 65537)
    return if line.nil?
    return respond(client, 414, '{"err":414}') if line.bytesize > 65536
    # The request line is read as Latin-1, as Python's http.server does
    words = line.force_encoding(Encoding::ISO_8859_1).encode(Encoding::UTF_8).scan(WORD)
    # The headers are not used, but read
    100.times do
      header = client.gets("\n", 65537)
      break if header.nil? || header == "\r\n" || header == "\n"
    end
    return respond(client, 400, '{"err":400}') unless words.length.between?(2, 3)
    return respond(client, 501, '{"err":501}') unless words[0] == 'GET'
    status, body = answer(parse_query(words[1]))
    respond(client, status, body)
  end
end

if $PROGRAM_NAME == __FILE__
  port = Integer(ENV.fetch('PORT', '8080'), 10)
  server = TCPServer.new('0.0.0.0', port)
  warn format('Calendar - GB proxy on port %d', port)
  begin
    loop do
      client = server.accept
      Thread.new(client) do |c|
        begin
          CalendarProxy.serve(c)
        rescue StandardError
          nil # an error is not logged either; the connection is closed without an answer
        ensure
          c.close
        end
      end
    end
  rescue Interrupt
    exit
  end
end
