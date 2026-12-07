package main

// The calendar part: iCal text -> events, repeating events, and pages of JSON. A port of ../python/proxy.py,
// with the same functions under the same names where Go allows it.
//
// A local date-time without its zone (Python's "naive" datetime) is kept here as a time.Time in UTC that
// holds the wall clock; epoch() turns it into seconds since 1970 for a zone.

import (
	"bytes"
	"encoding/json"
	"errors"
	"html"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	textMax      = 40        // title / location characters
	descMax      = 80        // description characters
	first        = 3         // the first events always go, without their description when it is tight
	alldaySlack  = 14 * 3600 // an all-day event still runs somewhere on earth this long after its UTC end
	day          = 86400     // seconds
	maxSteps     = 20000     // a repeating event is followed this many periods at most
	lastYear     = 9999      // Python's dates end here: going further is an error (the answer is 422)
	yearlyLimit  = 9000      // a yearly event stops here
	jsonOverhead = 16        // {"e":[],"x":...} around the events
)

var weekdays = map[string]int{"MO": 0, "TU": 1, "WE": 2, "TH": 3, "FR": 4, "SA": 5, "SU": 6}

var errOutOfRange = errors.New("date out of range")

// isSpace reports whether r is white space as Python's str.isspace sees it (Go's list plus 0x1c-0x1f).
func isSpace(r rune) bool {
	return unicode.IsSpace(r) || (r >= 0x1c && r <= 0x1f)
}

// spaceClass is the same white space as a regexp character class (Python's \s).
const spaceClass = `[\t-\r\x{1c}-\x{20}\x{85}\x{a0}\x{1680}\x{2000}-\x{200a}\x{2028}\x{2029}\x{202f}\x{205f}\x{3000}]`

// strip removes white space at both ends, as Python's str.strip().
func strip(s string) string {
	return strings.TrimFunc(s, isSpace)
}

// head returns the first n characters (not bytes) of s.
func head(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n])
}

// pyInt reads a whole number as Python's int() does; a number too big for Go is kept at the largest value.
func pyInt(s string) (int64, bool) {
	s = strip(s)
	// Python also takes 1_000: one _ between two digits
	if strings.Contains(s, "_") {
		digits := strings.TrimLeft(s, "+-")
		if strings.HasPrefix(digits, "_") || strings.HasSuffix(s, "_") || strings.Contains(s, "__") {
			return 0, false
		}
		s = strings.ReplaceAll(s, "_", "")
	}
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil && !errors.Is(err, strconv.ErrRange) {
		return 0, false
	}
	return n, true
}

// clamp returns v as a whole number between lo and hi, def when it is not a number.
func clamp(v string, lo, hi, def int64) int64 {
	n, ok := pyInt(v)
	if !ok {
		return def
	}
	return max(lo, min(hi, n))
}

// --- iCal text -> events ---------------------------------------------------------------------------

// unfold splits the text into content lines: a line starting with a space or tab continues the one before.
func unfold(text string) []string {
	text = strings.ReplaceAll(text, "\r\n", "\n")
	text = strings.ReplaceAll(text, "\r", "\n")
	var out []string
	for _, line := range strings.Split(text, "\n") {
		if (strings.HasPrefix(line, " ") || strings.HasPrefix(line, "\t")) && len(out) > 0 {
			out[len(out)-1] += line[1:]
		} else if line != "" {
			out = append(out, line)
		}
	}
	return out
}

// splitLine: 'DTSTART;TZID=Europe/Amsterdam:2026...' -> "DTSTART", {"TZID": "Europe/Amsterdam"}, "2026...".
func splitLine(line string) (string, map[string]string, string) {
	quoted := false
	for i := 0; i < len(line); i++ {
		if line[i] == '"' {
			quoted = !quoted
		} else if line[i] == ':' && !quoted {
			parts := strings.Split(line[:i], ";")
			params := map[string]string{}
			for _, p := range parts[1:] {
				k, v, _ := strings.Cut(p, "=")
				params[strings.ToUpper(k)] = strings.Trim(v, `"`)
			}
			return strings.ToUpper(parts[0]), params, line[i+1:]
		}
	}
	return strings.ToUpper(line), map[string]string{}, ""
}

var escaped = regexp.MustCompile(`\\([nN,;\\])`)

// text unescapes and flattens a TEXT value, cut to n characters.
func text(v string, n int) string {
	v = escaped.ReplaceAllStringFunc(v, func(m string) string {
		if m[1] == 'n' || m[1] == 'N' {
			return " "
		}
		return m[1:]
	})
	v = strings.Join(strings.FieldsFunc(v, isSpace), " ")
	r := []rune(v)
	if len(r) <= n {
		return v
	}
	return strings.TrimRightFunc(string(r[:n-2]), isSpace) + ".."
}

var (
	lineBreakTag = regexp.MustCompile(`(?i)<br` + spaceClass + `*/?>|</p>|</li>|</div>`)
	anyTag       = regexp.MustCompile(`<[^>]{0,300}>`)
)

// plain returns a description as plain text: Google sends HTML for events made on the web.
func plain(v string) string {
	v = lineBreakTag.ReplaceAllString(v, "\n")
	v = anyTag.ReplaceAllString(v, "")
	return strings.ReplaceAll(unescapeHTML(v), " ", " ")
}

var charRef = regexp.MustCompile(`&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\f <&#;]{1,32};?)`)

// unescapeHTML replaces &amp; &#233; &#xE9; and the like, as Python's html.unescape does.
func unescapeHTML(s string) string {
	if !strings.Contains(s, "&") {
		return s
	}
	return charRef.ReplaceAllStringFunc(s, func(ref string) string {
		if ref[1] != '#' {
			return html.UnescapeString(ref) // a named one: Go and Python share the HTML5 list
		}
		digits, base := strings.TrimSuffix(ref[2:], ";"), 10
		if digits[0] == 'x' || digits[0] == 'X' {
			digits, base = digits[1:], 16
		}
		num, err := strconv.ParseInt(digits, base, 64)
		switch {
		case err != nil || num > 0x10FFFF || (num >= 0xD800 && num <= 0xDFFF):
			return "�"
		case num == 0 || (num >= 0x80 && num <= 0x9F):
			return html.UnescapeString("&#" + strconv.FormatInt(num, 10) + ";") // Windows-1252, as Python
		case num <= 0x08 || num == 0x0B || (num >= 0x0E && num <= 0x1F) || num == 0x7F ||
			(num >= 0xFDD0 && num <= 0xFDEF) || num&0xFFFE == 0xFFFE:
			return "" // not a character for HTML
		}
		return string(rune(num))
	})
}

var zones = struct {
	sync.Mutex
	m map[string]*time.Location
}{m: map[string]*time.Location{}}

// zone returns the time zone with this name, def when there is no name or no such zone.
func zone(name string, def *time.Location) *time.Location {
	if name == "" || name == "Local" { // "Local" is Go's word for the server's own zone, not a real one
		return def
	}
	zones.Lock()
	defer zones.Unlock()
	if loc, ok := zones.m[name]; ok {
		return loc
	}
	loc, err := time.LoadLocation(name)
	if err != nil {
		return def
	}
	zones.m[name] = loc
	return loc
}

// The formats Python's strptime uses for %Y%m%d and %Y%m%dT%H%M%S, with the same leniency.
var (
	dateFormat     = regexp.MustCompile(`(?i)^(\d\d\d\d)(1[0-2]|0[1-9]|[1-9])(3[0-1]|[1-2]\d|0[1-9]|[1-9]| [1-9])`)
	dateTimeFormat = regexp.MustCompile(`(?i)^(\d\d\d\d)(1[0-2]|0[1-9]|[1-9])(3[0-1]|[1-2]\d|0[1-9]|[1-9]| [1-9])` +
		`T(2[0-3]|[0-1]\d|\d| \d)([0-5]\d|\d)(6[0-1]|[0-5]\d|\d)`)
)

// strptime reads a date or date-time as Python's datetime.strptime does: all of s must be used.
func strptime(format *regexp.Regexp, s string) (time.Time, error) {
	m := format.FindStringSubmatch(s)
	if m == nil || len(m[0]) != len(s) {
		return time.Time{}, errors.New("not a date")
	}
	var n [6]int
	for i, v := range m[1:] {
		n[i], _ = strconv.Atoi(strings.TrimSpace(v))
	}
	y, mo, d, h, mi, sec := n[0], n[1], n[2], n[3], n[4], n[5]
	if y < 1 || d > daysIn(y, mo) || sec > 59 {
		return time.Time{}, errors.New("not a date")
	}
	return time.Date(y, time.Month(mo), d, h, mi, sec, 0, time.UTC), nil
}

// when reads a DATE or DATE-TIME -> (local date-time, zone or nil for all-day). UTC times get time.UTC.
func when(params map[string]string, value string, def *time.Location) (time.Time, *time.Location, error) {
	value = strip(value)
	if params["VALUE"] == "DATE" || utf8.RuneCountInString(value) == 8 {
		d, err := strptime(dateFormat, head(value, 8))
		return d, nil, err
	}
	d, err := strptime(dateTimeFormat, head(value, 15))
	if strings.HasSuffix(value, "Z") {
		return d, time.UTC, err
	}
	return d, zone(params["TZID"], def), err
}

// epoch turns a local date-time in tz into seconds since 1970. All-day (tz nil): as UTC.
func epoch(d time.Time, tz *time.Location) int64 {
	if tz == nil {
		return d.Unix()
	}
	return localEpoch(d.Unix(), tz)
}

// localEpoch turns a wall clock (in seconds, as if it were UTC) in tz into seconds since 1970. A time in
// the hour that is skipped in spring or repeated in autumn takes the offset from before the clock change,
// as Python's zoneinfo does (fold=0); Go's time.Date would choose differently.
func localEpoch(wall int64, tz *time.Location) int64 {
	t := time.Unix(wall, 0).In(tz) // a first guess, at most a day away from the answer
	for i := 0; i < 10; i++ {
		_, off := t.Zone()
		start, end := t.ZoneBounds()
		// In wall clock time this offset runs from start + the larger of the two offsets around start,
		// to end + the larger of the two offsets around end
		if !start.IsZero() {
			_, before := start.Add(-time.Second).Zone()
			if wall < start.Unix()+int64(max(before, off)) {
				t = start.Add(-time.Second)
				continue
			}
		}
		if !end.IsZero() {
			_, after := end.Zone()
			if wall >= end.Unix()+int64(max(off, after)) {
				t = end
				continue
			}
		}
		return wall - int64(off)
	}
	_, off := t.Zone()
	return wall - int64(off)
}

// A content line: name, parameters, value.
type prop struct {
	name   string
	params map[string]string
	value  string
}

// One VEVENT as read from the calendar.
type event struct {
	uid       string
	rrule     map[string]string
	exdates   map[int64]bool
	hasRID    bool
	rid       int64 // RECURRENCE-ID: the start of the occurrence this one replaces
	title     string
	loc       string
	desc      string
	cancelled bool
	start     time.Time      // local date-time in tz
	tz        *time.Location // nil: all-day
	length    int64          // seconds
}

// parse reads the calendar -> (events, the calendar's own zone).
func parse(ics string) ([]*event, *time.Location) {
	lines := unfold(ics)
	calTZ := time.UTC
	for _, ln := range lines {
		if strings.HasPrefix(strings.ToUpper(ln), "X-WR-TIMEZONE:") {
			_, name, _ := strings.Cut(ln, ":")
			calTZ = zone(strip(name), time.UTC)
			break
		}
	}
	var events []*event
	var raw []prop
	inEvent, depth := false, 0
	for _, ln := range lines {
		name, params, value := splitLine(ln)
		if name == "BEGIN" {
			if strings.ToUpper(value) == "VEVENT" && !inEvent {
				inEvent, depth, raw = true, 0, nil
			} else if inEvent {
				depth++ // VALARM inside
			}
			continue
		}
		if name == "END" {
			if inEvent {
				if depth > 0 {
					depth--
				} else if strings.ToUpper(value) == "VEVENT" {
					if e := makeEvent(raw, calTZ); e != nil {
						events = append(events, e)
					}
					inEvent = false
				}
			}
			continue
		}
		if inEvent && depth == 0 {
			raw = append(raw, prop{name, params, value})
		}
	}
	return events, calTZ
}

// makeEvent turns the lines of one VEVENT into an event, nil when it has no usable start (Python: _event).
func makeEvent(raw []prop, calTZ *time.Location) *event {
	e := &event{exdates: map[int64]bool{}}
	var start, end time.Time
	var startTZ, endTZ *time.Location
	hasStart, hasEnd, hasDur := false, false, false
	var dur int64
	for _, p := range raw {
		var err error
		switch p.name {
		case "DTSTART":
			start, startTZ, err = when(p.params, p.value, calTZ)
			hasStart = true
		case "DTEND":
			end, endTZ, err = when(p.params, p.value, calTZ)
			hasEnd = true
		case "DURATION":
			dur, hasDur = duration(p.value), true
		case "UID":
			e.uid = p.value
		case "RRULE":
			e.rrule = map[string]string{}
			for _, part := range strings.Split(strings.ToUpper(p.value), ";") {
				if k, v, ok := strings.Cut(part, "="); ok {
					e.rrule[k] = v
				}
			}
		case "EXDATE":
			for _, v := range strings.Split(p.value, ",") {
				d, tz, err2 := when(p.params, v, calTZ)
				if err2 != nil {
					return nil
				}
				e.exdates[epoch(d, tz)] = true
			}
		case "RECURRENCE-ID":
			var d time.Time
			var tz *time.Location
			d, tz, err = when(p.params, p.value, calTZ)
			e.rid, e.hasRID = epoch(d, tz), true
		case "SUMMARY":
			e.title = text(p.value, textMax)
		case "LOCATION":
			e.loc = text(p.value, textMax)
		case "DESCRIPTION":
			e.desc = text(plain(p.value), descMax)
		case "STATUS":
			if strings.ToUpper(p.value) == "CANCELLED" {
				e.cancelled = true
			}
		}
		if err != nil {
			return nil
		}
	}
	if !hasStart {
		return nil
	}
	e.start, e.tz = start, startTZ
	// Length in seconds: from the dates for all-day, else between the two moments
	switch {
	case hasEnd && (endTZ == nil || e.tz == nil):
		e.length = end.Unix() - start.Unix()
	case hasEnd:
		e.length = epoch(end, endTZ) - epoch(start, startTZ)
	case hasDur:
		e.length = dur
	case e.tz == nil:
		e.length = day
	}
	if e.length < 0 {
		e.length = 0
	}
	return e
}

var durationFormat = regexp.MustCompile(`^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$`)

// duration reads a DURATION (P1W, PT1H30M) in seconds, 0 when it cannot be read. The sign is ignored.
func duration(v string) int64 {
	m := durationFormat.FindStringSubmatch(strings.ToUpper(strip(v)))
	if m == nil {
		return 0
	}
	var n [5]int64
	for i, s := range m[2:] {
		n[i], _ = pyInt(s)
	}
	w, d, h, mi, s := n[0], n[1], n[2], n[3], n[4]
	return (w*7+d)*day + h*3600 + mi*60 + s
}

// --- Repeating events ------------------------------------------------------------------------------

// A BYDAY item: position (0: every one) and weekday (0 Monday .. 6 Sunday).
type byDay struct{ pos, wd int }

var byDayFormat = regexp.MustCompile(`^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$`)

// byday reads BYDAY: "MO,3FR,-1SU".
func byday(rule map[string]string) []byDay {
	var out []byDay
	for _, p := range strings.Split(rule["BYDAY"], ",") {
		if m := byDayFormat.FindStringSubmatch(p); m != nil {
			pos, _ := pyInt(m[1]) // empty: 0
			out = append(out, byDay{small(pos), weekdays[m[2]]})
		}
	}
	return out
}

// small keeps a number from a rule within what an int holds, also on 32-bit machines; far beyond any
// day, month or position, so it still matches nothing.
func small(n int64) int {
	return int(max(-1<<30, min(1<<30, n)))
}

// ints reads a list of whole numbers such as BYMONTHDAY; what is not a number is skipped.
func ints(rule map[string]string, key string) []int {
	var out []int
	for _, p := range strings.Split(rule[key], ",") {
		if n, ok := pyInt(p); ok {
			out = append(out, small(n))
		}
	}
	return out
}

// date is midnight of y-m-d, as a local date.
func date(y, m, d int) time.Time {
	return time.Date(y, time.Month(m), d, 0, 0, 0, 0, time.UTC)
}

// combine is day at the time of day of start.
func combine(d, start time.Time) time.Time {
	return time.Date(d.Year(), d.Month(), d.Day(), start.Hour(), start.Minute(), start.Second(), 0, time.UTC)
}

// daysIn is the number of days in month m of year y.
func daysIn(y, m int) int {
	return date(y, m+1, 0).Day()
}

// weekday is 0 for Monday .. 6 for Sunday, as Python's.
func weekday(d time.Time) int {
	return (int(d.Weekday()) + 6) % 7
}

// mod is a % b, never negative (as Python's %).
func mod(a, b int) int {
	return ((a % b) + b) % b
}

// contains reports whether list holds v.
func contains(list []int, v int) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}

// monthDays returns the days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted.
func monthDays(y, m int, bd []byDay, bymonthday []int, startDay int) []int {
	last := daysIn(y, m)
	var days map[int]bool // nil: no rule yet
	if len(bymonthday) > 0 {
		days = map[int]bool{}
		for _, d := range bymonthday {
			if d <= 0 {
				d = last + 1 + d
			}
			if d >= 1 && d <= last {
				days[d] = true
			}
		}
	}
	if len(bd) > 0 {
		hit := map[int]bool{}
		for _, b := range bd {
			var same []int
			for d := 1; d <= last; d++ {
				if weekday(date(y, m, d)) == b.wd {
					same = append(same, d)
				}
			}
			if b.pos == 0 {
				for _, d := range same {
					hit[d] = true
				}
			} else if b.pos > 0 && b.pos <= len(same) {
				hit[same[b.pos-1]] = true
			} else if b.pos < 0 && -b.pos <= len(same) {
				hit[same[len(same)+b.pos]] = true
			}
		}
		if days == nil {
			days = hit
		} else {
			for d := range days {
				if !hit[d] {
					delete(days, d)
				}
			}
		}
	}
	if days == nil {
		days = map[int]bool{}
		if startDay <= last {
			days[startDay] = true
		}
	}
	var out []int
	for d := range days {
		out = append(out, d)
	}
	sort.Ints(out)
	return out
}

// setpos keeps the items BYSETPOS asks for (1 the first, -1 the last), sorted; all of them without BYSETPOS.
func setpos(items []time.Time, rule map[string]string) []time.Time {
	pos := ints(rule, "BYSETPOS")
	if len(pos) == 0 {
		return items
	}
	seen := map[int64]bool{}
	var out []time.Time
	for _, p := range pos {
		var d time.Time
		if p >= 1 && p <= len(items) {
			d = items[p-1]
		} else if p <= -1 && -p <= len(items) {
			d = items[len(items)+p]
		} else {
			continue
		}
		if !seen[d.Unix()] {
			seen[d.Unix()] = true
			out = append(out, d)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Before(out[j]) })
	return out
}

// occurrences returns the start times (local, in the event's zone) of a repeating event whose occurrence
// may overlap [lo, hi] (epoch). An error when the rule runs past the year 9999 or names a month that
// does not exist, as Python's dates then fail.
func occurrences(e *event, lo, hi int64) ([]time.Time, error) {
	rule, start, tz := e.rrule, e.start, e.tz
	freq := rule["FREQ"]
	interval := int(max(1, clamp(rule["INTERVAL"], 1, 10000, 1)))
	count := int(clamp(rule["COUNT"], 1, 100000, 0))
	hasUntil, until := false, int64(0)
	if rule["UNTIL"] != "" {
		def := tz
		if def == nil {
			def = time.UTC
		}
		d, utz, err := when(map[string]string{}, rule["UNTIL"], def)
		if err == nil {
			// A date-only UNTIL includes that whole day
			if utz == nil {
				until = epoch(d, def) + 86399
			} else {
				until = epoch(d, utz)
			}
			hasUntil = true
		}
	}
	bd, bymonthday, bymonth := byday(rule), ints(rule, "BYMONTHDAY"), ints(rule, "BYMONTH")
	wkst := 0
	if w, ok := weekdays[rule["WKST"]]; ok {
		wkst = w
	}
	var out []time.Time
	made := 0

	// emit handles one candidate date: false when the rule is over
	emit := func(d time.Time) bool {
		d = combine(d, start)
		if d.Before(start) {
			return true
		}
		t := epoch(d, tz)
		if hasUntil && t > until {
			return false
		}
		made++
		if t+e.length >= lo && t <= hi {
			out = append(out, d)
		}
		if count > 0 && made >= count {
			return false
		}
		return t <= hi
	}
	// emitAll emits the dates in order and stops at the first false, as Python's all()
	emitAll := func(days []time.Time) bool {
		for _, d := range days {
			if !emit(d) {
				return false
			}
		}
		return true
	}

	day0 := date(start.Year(), int(start.Month()), start.Day())
	// Without COUNT the past can be skipped: jump whole periods to just before lo
	skip := 0
	if count == 0 {
		gap := lo - e.length - epoch(start, tz)
		per := map[string]int64{"DAILY": day, "WEEKLY": 7 * day, "MONTHLY": 31 * day, "YEARLY": 366 * day}[freq]
		if gap > 0 && per > 0 {
			skip = max(0, int(gap/(per*int64(interval)))-1)
		}
	}
	n := skip
	for steps := 0; steps < maxSteps; steps++ {
		if freq == "DAILY" {
			d := day0.AddDate(0, 0, n*interval)
			if d.Year() > lastYear {
				return nil, errOutOfRange
			}
			hasDay := len(bd) == 0
			for _, b := range bd {
				hasDay = hasDay || weekday(d) == b.wd
			}
			ok := hasDay && (len(bymonth) == 0 || contains(bymonth, int(d.Month()))) &&
				(len(bymonthday) == 0 || contains(bymonthday, d.Day()))
			if ok && !emit(d) {
				break
			}
			if !ok && epoch(combine(d, start), tz) > hi {
				break
			}
		} else if freq == "WEEKLY" {
			week := day0.AddDate(0, 0, -mod(weekday(day0)-wkst, 7))
			if week.Year() < 1 {
				return nil, errOutOfRange
			}
			week = week.AddDate(0, 0, 7*n*interval)
			if week.Year() > lastYear {
				return nil, errOutOfRange
			}
			wds := []int{mod(weekday(day0)-wkst, 7)}
			if len(bd) > 0 {
				wds = nil
				for _, b := range bd {
					wds = append(wds, mod(b.wd-wkst, 7))
				}
				sort.Ints(wds)
			}
			var days []time.Time
			for _, w := range wds {
				d := week.AddDate(0, 0, w)
				if d.Year() > lastYear {
					return nil, errOutOfRange
				}
				if len(bymonth) == 0 || contains(bymonth, int(d.Month())) {
					days = append(days, d)
				}
			}
			if !emitAll(setpos(days, rule)) {
				break
			}
			if epoch(combine(week, start), tz) > hi {
				break
			}
		} else if freq == "MONTHLY" {
			mi := day0.Year()*12 + int(day0.Month()) - 1 + n*interval
			y, m := mi/12, mi%12+1
			if y > lastYear {
				return nil, errOutOfRange
			}
			var days []time.Time
			if len(bymonth) == 0 || contains(bymonth, m) {
				for _, d := range monthDays(y, m, bd, bymonthday, day0.Day()) {
					days = append(days, date(y, m, d))
				}
			}
			if !emitAll(setpos(days, rule)) {
				break
			}
			if epoch(date(y, m, 1), tz) > hi {
				break
			}
		} else if freq == "YEARLY" {
			y := day0.Year() + n*interval
			if y > yearlyLimit {
				break
			}
			months := bymonth
			if len(months) == 0 {
				months = []int{int(day0.Month())}
			}
			var days []time.Time
			for _, m := range months {
				if m < 1 || m > 12 {
					return nil, errors.New("no such month")
				}
				if len(bd) > 0 || len(bymonthday) > 0 || len(bymonth) > 0 {
					// BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
					for _, d := range monthDays(y, m, bd, bymonthday, day0.Day()) {
						days = append(days, date(y, m, d))
					}
				} else if day0.Day() <= daysIn(y, m) {
					days = append(days, date(y, m, day0.Day()))
				}
			}
			sort.SliceStable(days, func(i, j int) bool { return days[i].Before(days[j]) })
			if !emitAll(setpos(days, rule)) {
				break
			}
			if epoch(date(y, 1, 1), tz) > hi {
				break
			}
		} else {
			break
		}
		n++
	}
	return out, nil
}

// An event as the watch gets it.
type entry struct {
	start, end int64
	allDay     int
	title      string
	loc        string
	desc       string
}

// list is the entry as the watch reads it: [start, end, all-day, title, place, description].
func (e entry) list() []any {
	return []any{e.start, e.end, e.allDay, e.title, e.loc, e.desc}
}

// events returns all events that run or start between lo and hi (epoch), by start.
func events(ics string, lo, hi int64, allday bool) ([]entry, error) {
	evs, _ := parse(ics)
	// Changed single occurrences replace the one the rule gives: (uid, original start)
	type occurrence struct {
		uid   string
		start int64
	}
	moved := map[occurrence]bool{}
	for _, e := range evs {
		if e.hasRID {
			moved[occurrence{e.uid, e.rid}] = true
		}
	}
	var out []entry
	for _, e := range evs {
		ad := e.tz == nil
		if (ad && !allday) || e.cancelled {
			continue
		}
		slack := int64(0)
		if ad {
			slack = alldaySlack
		}
		repeats := len(e.rrule) > 0 && !e.hasRID
		starts := []time.Time{e.start}
		if repeats {
			var err error
			if starts, err = occurrences(e, lo-slack, hi); err != nil {
				return nil, err
			}
		}
		for _, s := range starts {
			t := epoch(s, e.tz)
			if repeats && (e.exdates[t] || moved[occurrence{e.uid, t}]) {
				continue
			}
			end := t + e.length
			if t > hi || end+slack <= lo {
				continue
			}
			allDay := 0
			if ad {
				allDay = 1
			}
			out = append(out, entry{t, end, allDay, e.title, e.loc, e.desc})
		}
	}
	// By start, then all-day first, then by end
	sort.SliceStable(out, func(i, j int) bool {
		a, b := out[i], out[j]
		if a.start != b.start {
			return a.start < b.start
		}
		if a.allDay != b.allDay {
			return a.allDay > b.allDay
		}
		return a.end < b.end
	})
	return out, nil
}

// --- Pages -----------------------------------------------------------------------------------------

// trim returns the first events that fit in size bytes of JSON, and the start of the first one left out
// (0: none). The first ones always go, without description when that helps. Events with the same start
// stay together, so the next page can go on from that start.
func trim(ev []entry, size int) ([]entry, int64) {
	out := []entry{}
	used := jsonOverhead
	for i, e := range ev {
		b := len(toJSON(e.list())) + 1
		if used+b > size {
			if i >= first && e.start != out[len(out)-1].start {
				return out, e.start
			}
			if i < first {
				e.desc = ""
				b = len(toJSON(e.list())) + 1
			}
		}
		out = append(out, e)
		used += b
	}
	return out, 0
}

// toJSON writes v as compact JSON in UTF-8, with < > & as they are (as Python's json.dumps).
func toJSON(v any) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return []byte(`{"err":500}`) // not reached: only numbers and valid UTF-8 text go in
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
}
