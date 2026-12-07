package main

import (
	"cmp"
	"html"
	"math"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	day = 24 * 60 * 60
	// An all-day event starts and ends at 00:00 UTC, but its day is not over everywhere on earth until 14 hours later.
	allDaySlack = 14 * 60 * 60
)

// An event as the watch gets it.
type entry struct {
	start, end  int64
	allDay      int // 1 for an all-day event
	title       string
	location    string
	description string
}

// A VEVENT. Its start is a wall clock time kept in a time.Time in UTC; unix() turns it into a moment in tz.
type event struct {
	uid, title, location, description string

	start        time.Time
	tz           *time.Location // nil for an all-day event
	length       int64          // seconds
	rule         map[string]string
	until        int64 // the last moment the rule may start an occurrence
	exdates      map[int64]bool
	recurrenceID *int64 // set when this event replaces one occurrence of a repeating event
	cancelled    bool
}

type property struct {
	name   string
	params map[string]string
	value  string
}

// events returns the calendar's events for one page, sorted by start, all-day first, then by end. A first page
// gets what still runs at from or begins before to, a follow-up page what begins from from on.
func events(ics string, from, to int64, followUp, withAllDay bool) []entry {
	parsed := parse(ics)
	type occurrence struct {
		uid   string
		start int64
	}
	replaced := map[occurrence]bool{}
	for _, e := range parsed {
		if e.recurrenceID != nil {
			replaced[occurrence{e.uid, *e.recurrenceID}] = true
		}
	}

	var out []entry
	for _, e := range parsed {
		allDay, slack := 0, int64(0)
		if e.tz == nil {
			allDay, slack = 1, allDaySlack
		}
		if e.cancelled || (allDay == 1 && !withAllDay) {
			continue
		}
		repeats := len(e.rule) > 0 && e.recurrenceID == nil
		starts := []time.Time{e.start}
		if repeats {
			starts = occurrences(e, from-slack, to)
		}
		for _, s := range starts {
			start := unix(s, e.tz)
			end := start + e.length
			if repeats && (e.exdates[start] || replaced[occurrence{e.uid, start}]) {
				continue
			}
			if start >= to || (followUp && start < from) || (!followUp && end+slack <= from) {
				continue
			}
			out = append(out, entry{start, end, allDay, e.title, e.location, e.description})
		}
	}
	slices.SortStableFunc(out, func(a, b entry) int {
		return cmp.Or(cmp.Compare(a.start, b.start), cmp.Compare(b.allDay, a.allDay), cmp.Compare(a.end, b.end))
	})
	return out
}

func parse(ics string) []*event {
	lines := unfold(ics)
	calTZ := time.UTC // for times without a TZID
	for _, line := range lines {
		if name, value, _ := strings.Cut(line, ":"); strings.EqualFold(name, "X-WR-TIMEZONE") {
			calTZ = zone(strings.TrimSpace(value), time.UTC)
			break
		}
	}

	var events []*event
	var props []property
	inEvent, depth := false, 0 // depth counts the components inside the event, such as VALARM
	for _, line := range lines {
		p := splitLine(line)
		switch {
		case p.name == "BEGIN":
			if inEvent {
				depth++
			} else if strings.EqualFold(p.value, "VEVENT") {
				inEvent, depth, props = true, 0, nil
			}
		case p.name == "END":
			if inEvent && depth > 0 {
				depth--
			} else if inEvent && strings.EqualFold(p.value, "VEVENT") {
				if e := newEvent(props, calTZ); e != nil {
					events = append(events, e)
				}
				inEvent = false
			}
		case inEvent && depth == 0:
			props = append(props, p)
		}
	}
	return events
}

// unfold returns the content lines: a line that starts with a space or tab continues the one before.
func unfold(ics string) []string {
	ics = strings.NewReplacer("\r\n", "\n", "\r", "\n").Replace(ics)
	var lines []string
	for _, line := range strings.Split(ics, "\n") {
		if len(lines) > 0 && (strings.HasPrefix(line, " ") || strings.HasPrefix(line, "\t")) {
			lines[len(lines)-1] += line[1:]
		} else if line != "" {
			lines = append(lines, line)
		}
	}
	return lines
}

// splitLine splits a line such as DTSTART;TZID=Europe/Amsterdam:20261207T090000. A colon in quotes is part
// of a parameter.
func splitLine(line string) property {
	quoted := false
	for i, c := range line {
		if c == '"' {
			quoted = !quoted
		} else if c == ':' && !quoted {
			parts := strings.Split(line[:i], ";")
			params := map[string]string{}
			for _, p := range parts[1:] {
				k, v, _ := strings.Cut(p, "=")
				params[strings.ToUpper(k)] = strings.Trim(v, `"`)
			}
			return property{strings.ToUpper(parts[0]), params, line[i+1:]}
		}
	}
	return property{name: strings.ToUpper(line)}
}

// newEvent makes an event of the properties of one VEVENT, nil when it cannot be read.
func newEvent(props []property, calTZ *time.Location) *event {
	e := &event{exdates: map[int64]bool{}}
	var end time.Time
	var endTZ *time.Location
	var hasStart, hasEnd, hasDuration bool
	var duration int64
	for _, p := range props {
		var err error
		switch p.name {
		case "DTSTART":
			e.start, e.tz, err = parseTime(p.params, p.value, calTZ)
			hasStart = true
		case "DTEND":
			end, endTZ, err = parseTime(p.params, p.value, calTZ)
			hasEnd = true
		case "DURATION":
			duration, hasDuration = parseDuration(p.value), true
		case "UID":
			e.uid = p.value
		case "RRULE":
			e.rule = map[string]string{}
			for _, part := range strings.Split(strings.ToUpper(p.value), ";") {
				if k, v, ok := strings.Cut(part, "="); ok {
					e.rule[k] = v
				}
			}
		case "EXDATE":
			for _, v := range strings.Split(p.value, ",") {
				t, tz, err := parseTime(p.params, v, calTZ)
				if err != nil {
					return nil
				}
				e.exdates[unix(t, tz)] = true
			}
		case "RECURRENCE-ID":
			var t time.Time
			var tz *time.Location
			if t, tz, err = parseTime(p.params, p.value, calTZ); err == nil {
				id := unix(t, tz)
				e.recurrenceID = &id
			}
		case "SUMMARY":
			e.title = clean(p.value, 40)
		case "LOCATION":
			e.location = clean(p.value, 40)
		case "DESCRIPTION":
			e.description = clean(plainText(p.value), 80)
		case "STATUS":
			e.cancelled = strings.EqualFold(p.value, "CANCELLED")
		}
		if err != nil {
			return nil
		}
	}
	if !hasStart {
		return nil
	}
	switch {
	case hasEnd && (e.tz == nil || endTZ == nil):
		e.length = end.Unix() - e.start.Unix() // a date on either side: compare the wall clocks
	case hasEnd:
		e.length = unix(end, endTZ) - unix(e.start, e.tz)
	case hasDuration:
		e.length = duration
	case e.tz == nil:
		e.length = day
	}
	e.length = max(e.length, 0)

	e.until = math.MaxInt64
	if v := e.rule["UNTIL"]; v != "" {
		def := cmp.Or(e.tz, time.UTC)
		t, tz, err := parseTime(nil, v, def)
		switch {
		case err != nil:
			return nil
		case tz == nil:
			e.until = unix(t, def) + day - 1 // a date includes that whole day
		default:
			e.until = unix(t, tz)
		}
	}
	return e
}

// parseTime reads a DATE or DATE-TIME. The zone is nil for a date, UTC for a time that ends in Z.
func parseTime(params map[string]string, value string, calTZ *time.Location) (time.Time, *time.Location, error) {
	value = strings.TrimSpace(value)
	if params["VALUE"] == "DATE" || len(value) == 8 {
		t, err := time.Parse("20060102", value[:min(len(value), 8)])
		return t, nil, err
	}
	t, err := time.Parse("20060102T150405", value[:min(len(value), 15)])
	if strings.HasSuffix(value, "Z") {
		return t, time.UTC, err
	}
	return t, zone(params["TZID"], calTZ), err
}

var zones sync.Map // name -> *time.Location: loading a zone reads a file each time

func zone(name string, def *time.Location) *time.Location {
	if name == "" || name == "Local" { // "Local" would be the server's own zone
		return def
	}
	if loc, ok := zones.Load(name); ok {
		return loc.(*time.Location)
	}
	loc, err := time.LoadLocation(name)
	if err != nil {
		return def
	}
	zones.Store(name, loc)
	return loc
}

// unix returns the moment the wall clock w shows in tz; a date (tz nil) counts as UTC.
//
// When the clock goes back, an hour comes twice: the first one counts. When it goes forward, an hour is
// skipped: a time in it gets the offset from before the change. time.Date does not promise either, so the
// offset of a day earlier is tried first, then the one in force at that moment.
func unix(w time.Time, tz *time.Location) int64 {
	wall := w.Unix()
	if tz == nil {
		return wall
	}
	_, before := time.Unix(wall-day, 0).In(tz).Zone()
	t := wall - int64(before)
	if _, now := time.Unix(t, 0).In(tz).Zone(); now != before {
		// The clock changed in the last day. Use the new offset, unless w is in the skipped hour.
		if _, check := time.Unix(wall-int64(now), 0).In(tz).Zone(); check == now {
			t = wall - int64(now)
		}
	}
	return t
}

var durationFormat = regexp.MustCompile(`^[+-]?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$`)

// parseDuration reads a DURATION such as PT1H30M in seconds, 0 when it cannot.
func parseDuration(v string) int64 {
	m := durationFormat.FindStringSubmatch(strings.ToUpper(strings.TrimSpace(v)))
	if m == nil {
		return 0
	}
	var seconds int64
	for i, unit := range []int64{7 * day, day, 3600, 60, 1} {
		n, _ := strconv.ParseInt(m[i+1], 10, 64)
		seconds += n * unit
	}
	return seconds
}

var unescape = strings.NewReplacer(`\\`, `\`, `\n`, " ", `\N`, " ", `\,`, ",", `\;`, ";")

// clean turns a TEXT value into one line of at most limit characters; a cut text ends with "..".
func clean(v string, limit int) string {
	v = strings.Join(strings.Fields(unescape.Replace(v)), " ")
	if r := []rune(v); len(r) > limit {
		return strings.TrimRight(string(r[:limit-2]), " ") + ".."
	}
	return v
}

var (
	lineBreak = regexp.MustCompile(`(?i)<br\s*/?>|</p>|</li>|</div>`)
	tag       = regexp.MustCompile(`<[^>]{0,300}>`)
)

// plainText takes the HTML out of a description: Google sends HTML for events made on the web.
func plainText(v string) string {
	v = lineBreak.ReplaceAllString(v, " ")
	return html.UnescapeString(tag.ReplaceAllString(v, ""))
}

var weekdays = map[string]time.Weekday{
	"SU": time.Sunday, "MO": time.Monday, "TU": time.Tuesday, "WE": time.Wednesday,
	"TH": time.Thursday, "FR": time.Friday, "SA": time.Saturday,
}

// A BYDAY item such as 3FR (the third Friday) or -1SU (the last Sunday). n is 0 for every one.
type weekdayRule struct {
	n   int
	day time.Weekday
}

var byDayFormat = regexp.MustCompile(`^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$`)

func parseByDay(v string) []weekdayRule {
	var out []weekdayRule
	for _, s := range strings.Split(v, ",") {
		if m := byDayFormat.FindStringSubmatch(s); m != nil {
			n, _ := strconv.Atoi(m[1])
			out = append(out, weekdayRule{n, weekdays[m[2]]})
		}
	}
	return out
}

// matches reports whether d, in a month of last days, is this weekday and, with n set, the nth of the month.
func (w weekdayRule) matches(d time.Time, last int) bool {
	nth, nthFromEnd := (d.Day()-1)/7+1, -((last-d.Day())/7 + 1)
	return d.Weekday() == w.day && (w.n == 0 || w.n == nth || w.n == nthFromEnd)
}

func ints(v string) []int {
	var out []int
	for _, s := range strings.Split(v, ",") {
		if n, err := strconv.Atoi(s); err == nil {
			out = append(out, n)
		}
	}
	return out
}

// allows reports whether a BYMONTH or BYMONTHDAY list allows v: an empty list allows everything.
func allows(list []int, v int) bool {
	return len(list) == 0 || slices.Contains(list, v)
}

// occurrences returns the starts (wall clock, as e.start) of a repeating event that may overlap lo..hi.
func occurrences(e *event, lo, hi int64) []time.Time {
	r := e.rule
	interval, _ := strconv.Atoi(r["INTERVAL"])
	interval = max(interval, 1)
	count, _ := strconv.Atoi(r["COUNT"]) // 0: no limit
	byDay := parseByDay(r["BYDAY"])
	byMonthDay, byMonth, bySetPos := ints(r["BYMONTHDAY"]), ints(r["BYMONTH"]), ints(r["BYSETPOS"])
	wkst, ok := weekdays[r["WKST"]]
	if !ok {
		wkst = time.Monday
	}
	daysIntoWeek := func(w time.Weekday) int { return (int(w) - int(wkst) + 7) % 7 }
	first := time.Date(e.start.Year(), e.start.Month(), e.start.Day(), 0, 0, 0, 0, time.UTC)

	var out []time.Time
	made := 0
	// add takes one day the rule gives; false when the rule has ended.
	add := func(d time.Time) bool {
		d = d.Add(e.start.Sub(first)) // the event's time of day
		if d.Before(e.start) {
			return true
		}
		t := unix(d, e.tz)
		if t > e.until {
			return false
		}
		made++
		if t+e.length >= lo && t <= hi {
			out = append(out, d)
		}
		return (count == 0 || made < count) && t <= hi
	}

	n := 0 // the period: 0 is the one of the first start
	// Without COUNT nothing before lo has to be counted, so start a period before it.
	period := map[string]int64{"DAILY": day, "WEEKLY": 7 * day, "MONTHLY": 31 * day, "YEARLY": 366 * day}[r["FREQ"]]
	if gap := lo - e.length - unix(e.start, e.tz); count == 0 && period > 0 && gap > 0 {
		n = max(0, int(gap/(period*int64(interval)))-1)
	}
	for steps := 0; steps < 20000; steps, n = steps+1, n+1 {
		var from time.Time // the first day of the period
		var days []time.Time
		switch r["FREQ"] {
		case "DAILY":
			from = first.AddDate(0, 0, n*interval)
			weekdayOK := len(byDay) == 0 || slices.ContainsFunc(byDay, func(w weekdayRule) bool { return w.day == from.Weekday() })
			if weekdayOK && allows(byMonth, int(from.Month())) && allows(byMonthDay, from.Day()) {
				days = []time.Time{from}
			}
		case "WEEKLY":
			from = first.AddDate(0, 0, 7*n*interval-daysIntoWeek(first.Weekday()))
			offsets := []int{daysIntoWeek(first.Weekday())}
			if len(byDay) > 0 {
				offsets = nil
				for _, w := range byDay {
					offsets = append(offsets, daysIntoWeek(w.day))
				}
				slices.Sort(offsets)
			}
			for _, o := range offsets {
				if d := from.AddDate(0, 0, o); allows(byMonth, int(d.Month())) {
					days = append(days, d)
				}
			}
		case "MONTHLY":
			from = time.Date(first.Year(), first.Month()+time.Month(n*interval), 1, 0, 0, 0, 0, time.UTC)
			if allows(byMonth, int(from.Month())) {
				days = monthDays(from, byDay, byMonthDay, first.Day())
			}
		case "YEARLY":
			// A BYDAY with a position counts within each month here, not within the year: rare, and simpler.
			from = time.Date(first.Year()+n*interval, 1, 1, 0, 0, 0, 0, time.UTC)
			months := byMonth
			if len(months) == 0 {
				months = []int{int(first.Month())}
			}
			for _, m := range months {
				if m >= 1 && m <= 12 {
					days = append(days, monthDays(from.AddDate(0, m-1, 0), byDay, byMonthDay, first.Day())...)
				}
			}
			slices.SortFunc(days, time.Time.Compare)
		default:
			return nil
		}
		for _, d := range setPos(days, bySetPos) {
			if !add(d) {
				return out
			}
		}
		if unix(from, e.tz) > hi {
			break
		}
	}
	return out
}

// monthDays returns the days of the month that BYDAY and BYMONTHDAY pick, or without those the event's own day.
func monthDays(month time.Time, byDay []weekdayRule, byMonthDay []int, ownDay int) []time.Time {
	last := month.AddDate(0, 1, -1).Day()
	var out []time.Time
	for d := 1; d <= last; d++ {
		date := month.AddDate(0, 0, d-1)
		ok := d == ownDay
		if len(byDay) > 0 || len(byMonthDay) > 0 {
			// A negative BYMONTHDAY counts from the end: -1 is the last day.
			ok = (len(byMonthDay) == 0 || slices.Contains(byMonthDay, d) || slices.Contains(byMonthDay, d-last-1)) &&
				(len(byDay) == 0 || slices.ContainsFunc(byDay, func(w weekdayRule) bool { return w.matches(date, last) }))
		}
		if ok {
			out = append(out, date)
		}
	}
	return out
}

// setPos keeps the days of one period that BYSETPOS picks: 1 the first, -1 the last.
func setPos(days []time.Time, positions []int) []time.Time {
	if len(positions) == 0 {
		return days
	}
	var picked []int
	for _, p := range positions {
		if p < 0 {
			p += len(days) + 1
		}
		if p >= 1 && p <= len(days) {
			picked = append(picked, p-1)
		}
	}
	slices.Sort(picked)
	var out []time.Time
	for _, i := range slices.Compact(picked) {
		out = append(out, days[i])
	}
	return out
}
