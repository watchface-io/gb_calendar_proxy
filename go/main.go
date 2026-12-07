// Your own proxy for the Garmin watch app "Calendar - GB": it fetches a Google calendar and answers with the
// events the watch asks for, as described in ../PROTOCOL.md.
//
// Settings: PORT (8080), PROXY_SECRET (a request must then carry t=<secret>), ICAL_TEST_FEED (tests only: a
// file that is read in place of the calendar).
package main

import (
	"bytes"
	"cmp"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
	_ "time/tzdata" // for systems without time zone files
)

// Only Google's own calendar addresses are fetched.
var calendarURL = regexp.MustCompile(`^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$`)

const maxCalendarSize = 8 << 20

var client = &http.Client{Timeout: 8 * time.Second}

func main() {
	port := cmp.Or(os.Getenv("PORT"), "8080")
	log.Printf("Calendar - GB proxy on port %s", port)
	// Requests are never logged: they hold the secret address of a calendar.
	log.Fatal(http.ListenAndServe(":"+port, http.HandlerFunc(serve)))
}

func serve(w http.ResponseWriter, r *http.Request) {
	status, body := answer(r.URL.Query())
	if body == nil {
		body = fmt.Appendf(nil, `{"err":%d}`, status)
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", strconv.Itoa(len(body))) // else Go sends a long answer in chunks
	w.WriteHeader(status)
	w.Write(body)
}

// answer returns the status and the JSON for one request; no JSON when it failed.
func answer(q url.Values) (int, []byte) {
	if secret := os.Getenv("PROXY_SECRET"); secret != "" && subtle.ConstantTimeCompare([]byte(q.Get("t")), []byte(secret)) != 1 {
		return http.StatusForbidden, nil
	}
	now := time.Now().Unix()
	from := intParam(q, "s", now)
	to := intParam(q, "e", now+366*day)
	size := min(7000, max(700, intParam(q, "mem", 15000)/5)) // a fifth of the watch's free memory
	withAllDay := q.Get("a") != "0"

	address := strings.TrimSpace(q.Get("u"))
	holidays := q.Get("hd") != ""
	if holidays {
		var ok bool
		if address, ok = holidayAddress(q.Get("hd"), q.Get("l")); !ok {
			return http.StatusNotFound, nil
		}
		withAllDay = true
	} else if !calendarURL.MatchString(address) {
		return http.StatusBadRequest, nil
	}

	ics, status := fetch(address)
	if status != http.StatusOK {
		return status, nil
	}
	if !strings.Contains(strings.ToUpper(ics[:min(len(ics), 2000)]), "BEGIN:VCALENDAR") {
		return http.StatusUnprocessableEntity, nil
	}
	if holidays {
		ics = dropObservances(ics)
	}
	return http.StatusOK, page(events(ics, from, to, q.Get("c") == "1", withAllDay), int(size))
}

func intParam(q url.Values, name string, def int64) int64 {
	if n, err := strconv.ParseInt(q.Get(name), 10, 64); err == nil {
		return n
	}
	return def
}

// fetch returns the calendar, or the status for the watch when it cannot.
func fetch(address string) (string, int) {
	if path := os.Getenv("ICAL_TEST_FEED"); path != "" {
		data, err := os.ReadFile(path)
		if err != nil {
			return "", http.StatusBadGateway
		}
		return string(data), http.StatusOK
	}
	req, err := http.NewRequest("GET", address, nil)
	if err != nil {
		return "", http.StatusNotFound // a broken %-code: Google would refuse it too
	}
	req.Header.Set("User-Agent", "CalendarGBProxy/1.0")
	req.Header.Set("Accept", "text/calendar")
	resp, err := client.Do(req)
	if err != nil {
		return "", failed(err)
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusOK:
	case 400, 401, 403, 404, 410:
		return "", http.StatusNotFound // a reset or mistyped address
	default:
		return "", http.StatusBadGateway
	}
	// Sent on somewhere else, such as a login page: not a calendar.
	if !calendarURL.MatchString(resp.Request.URL.String()) {
		return "", http.StatusNotFound
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxCalendarSize+1))
	if err != nil {
		return "", failed(err)
	}
	if len(data) > maxCalendarSize {
		return "", http.StatusRequestEntityTooLarge
	}
	return strings.ToValidUTF8(string(data), "�"), http.StatusOK
}

func failed(err error) int {
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return http.StatusGatewayTimeout
	}
	return http.StatusBadGateway
}

// holidayAddress returns Google's public holiday calendar for the app's country number and the watch's
// language number.
func holidayAddress(country, language string) (string, bool) {
	var table struct {
		Languages map[string][2]string `json:"languages"`
		Countries []string             `json:"countries"`
	}
	data, err := readHolidays()
	if err != nil || json.Unmarshal(data, &table) != nil {
		return "", false
	}
	lang, ok := table.Languages[language]
	if !ok {
		lang = [2]string{"en", "usa"}
	}
	code, name := lang[0], lang[1]
	if n, err := strconv.Atoi(country); err == nil && n >= 1 && n <= len(table.Countries) {
		name = table.Countries[n-1]
	}
	return fmt.Sprintf("https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics", code, name), true
}

// readHolidays reads holidays.json from next to the program or the working folder, or one folder up.
func readHolidays() ([]byte, error) {
	exe, _ := os.Executable()
	here := filepath.Dir(exe)
	var err error
	for _, dir := range []string{here, ".", filepath.Join(here, ".."), ".."} {
		var data []byte
		if data, err = os.ReadFile(filepath.Join(dir, "holidays.json")); err == nil {
			return data, nil
		}
	}
	return nil, err
}

var (
	folded     = regexp.MustCompile(`\r?\n[ \t]`)
	observance = regexp.MustCompile(`(?m)^DESCRIPTION[^:\n]*:.*\\n`)
)

// dropObservances takes Black Friday, the clock change and the like out of a holiday calendar: their
// description has a second line, that of a public holiday has not.
func dropObservances(ics string) string {
	parts := strings.Split(folded.ReplaceAllString(ics, ""), "BEGIN:VEVENT")
	var b strings.Builder
	b.WriteString(parts[0])
	for _, p := range parts[1:] {
		if !observance.MatchString(p) {
			b.WriteString("BEGIN:VEVENT" + p)
		}
	}
	return b.String()
}

// page returns the answer: the events that fit in size bytes, and in x the start of the first one left out.
// The first three always go, without their description if that makes them fit. Events with the same start
// stay together, so the next page can begin at that start.
func page(evs []entry, size int) []byte {
	rows := []json.RawMessage{}
	used := 16 // {"e":[],"x":...}
	var next int64
	for i, e := range evs {
		row := e.json()
		if used+len(row)+1 > size {
			if i >= 3 && e.start != evs[i-1].start {
				next = e.start
				break
			}
			if i < 3 {
				e.description = ""
				row = e.json()
			}
		}
		rows = append(rows, row)
		used += len(row) + 1
	}
	return toJSON(struct {
		Events []json.RawMessage `json:"e"`
		Next   int64             `json:"x"`
	}{rows, next})
}

func (e entry) json() []byte {
	return toJSON([]any{e.start, e.end, e.allDay, e.title, e.location, e.description})
}

// toJSON leaves < > & as they are: the watch reads the text, not a browser.
func toJSON(v any) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	enc.Encode(v) // numbers and strings only: cannot fail
	return bytes.TrimSpace(buf.Bytes())
}
