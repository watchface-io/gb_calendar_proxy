// Calendar - GB: your own proxy, in Go (standard library only).
//
//	go run .            listens on port 8080 (PORT=... for another one)
//
// The watch asks this program for a part of a Google Calendar, the program fetches the calendar's secret
// iCal address from Google and answers with the events as a small piece of JSON. See ../PROTOCOL.md.
// It is a port of ../python/proxy.py and gives the same answers.
//
// Settings (environment variables, all optional):
//
//	PORT            the port to listen on (8080)
//	PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
//	ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)
package main

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
	_ "time/tzdata" // time zones built in, for systems without zone files
	"unicode/utf8"
)

const (
	timeout      = 8 * time.Second // to wait for Google
	maxBytes     = 8 * 1024 * 1024 // a bigger calendar is refused (413)
	bytesMin     = 700             // the size of an answer: at least
	bytesMax     = 7000            // at most
	bytesDefault = 3000            // without mem
	memShare     = 5               // an answer may take 1/5 of the watch's free memory (mem)
)

// Only Google's own calendar addresses are ever fetched
var urlPattern = regexp.MustCompile(`^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$`)

const holidayAddress = "https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics"

var client = &http.Client{Timeout: timeout}

// --- Fetching --------------------------------------------------------------------------------------

// fetch returns 200 and the calendar, or the status for the watch (404 address refused, 413 too big,
// 502 Google down, 504 too slow).
func fetch(url string) (int, string) {
	if test := os.Getenv("ICAL_TEST_FEED"); test != "" {
		data, err := os.ReadFile(test)
		if err != nil {
			return 502, ""
		}
		// Read as Python reads a text file: any line ending becomes \n
		s := strings.ReplaceAll(decode(data), "\r\n", "\n")
		return 200, strings.ReplaceAll(s, "\r", "\n")
	}
	req, err := http.NewRequest("GET", url, nil)
	if err != nil {
		return 404, "" // an address Go cannot read (a bad %-code): Google would refuse it too
	}
	req.Header.Set("User-Agent", "CalendarGBProxy/1.0")
	req.Header.Set("Accept", "text/calendar")
	resp, err := client.Do(req)
	if err != nil {
		return failure(err), ""
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		switch resp.StatusCode {
		case 400, 401, 403, 404, 410:
			return 404, ""
		}
		return 502, ""
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxBytes+1))
	if err != nil {
		return failure(err), ""
	}
	if len(data) > maxBytes {
		return 413, ""
	}
	// Sent on to another page (a login page): not a calendar
	if !urlPattern.MatchString(resp.Request.URL.String()) {
		return 404, ""
	}
	return 200, decode(data)
}

// failure is the status for a request to Google that did not work: 504 when it took too long, else 502.
func failure(err error) int {
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return 504
	}
	return 502
}

// decode turns bytes into text; a byte that is not valid UTF-8 becomes U+FFFD.
func decode(b []byte) string {
	if utf8.Valid(b) {
		return string(b)
	}
	var sb strings.Builder
	for len(b) > 0 {
		r, size := utf8.DecodeRune(b) // utf8.RuneError for a bad byte
		sb.WriteRune(r)
		b = b[size:]
	}
	return sb.String()
}

// --- Holidays --------------------------------------------------------------------------------------

// holidayURL returns the address of Google's public holiday calendar for the app's country and language
// numbers, false without a usable holidays.json (next to the program or in the working folder, or one
// folder up from either).
func holidayURL(country, lang string) (string, bool) {
	var here []string
	if exe, err := os.Executable(); err == nil {
		here = append(here, filepath.Dir(exe))
	}
	if wd, err := os.Getwd(); err == nil {
		here = append(here, wd)
	}
	var paths []string
	for _, dir := range here {
		paths = append(paths, filepath.Join(dir, "holidays.json"))
	}
	for _, dir := range here {
		paths = append(paths, filepath.Join(dir, "..", "holidays.json"))
	}
	for _, path := range paths {
		if _, err := os.Stat(path); err != nil {
			continue
		}
		var table struct {
			Languages map[string][]string `json:"languages"`
			Countries []string            `json:"countries"`
		}
		data, err := os.ReadFile(path)
		if err != nil || json.Unmarshal(data, &table) != nil {
			return "", false
		}
		language, ok := table.Languages[strconv.FormatInt(clamp(lang, 0, 1<<30, 0), 10)]
		if !ok {
			language = []string{"en", "usa"}
		}
		if len(language) != 2 {
			return "", false
		}
		code, name := language[0], language[1]
		if c := clamp(country, 0, int64(len(table.Countries)), 0); c > 0 {
			name = table.Countries[c-1]
		}
		return fmt.Sprintf(holidayAddress, code, name), true
	}
	return "", false
}

var (
	folded     = regexp.MustCompile(`\r?\n[ \t]`)
	observance = regexp.MustCompile(`(?m)^DESCRIPTION[^:\n]*:.*\\n`)
)

// noObservances leaves out the observances of a holiday calendar (Black Friday, the clock change): their
// description has a second line, a public holiday's has one.
func noObservances(ics string) string {
	ics = folded.ReplaceAllString(ics, "")
	var out strings.Builder
	for len(ics) > 0 {
		// One part: from here up to the next BEGIN:VEVENT
		next := strings.Index(ics[1:], "BEGIN:VEVENT")
		part := ics
		if next >= 0 {
			part = ics[:next+1]
		}
		if !observance.MatchString(part) {
			out.WriteString(part)
		}
		ics = ics[len(part):]
	}
	return out.String()
}

// --- One request -----------------------------------------------------------------------------------

// answer handles one request (q: the query) -> status, body.
func answer(q map[string]string) (int, []byte) {
	secret := os.Getenv("PROXY_SECRET")
	if secret != "" && subtle.ConstantTimeCompare([]byte(q["t"]), []byte(secret)) != 1 {
		return 403, []byte(`{"err":403}`)
	}
	now := time.Now().Unix()
	start := clamp(q["s"], 0, 1<<40, now)
	end := clamp(q["e"], 0, 1<<40, now+366*day)
	followUp := q["c"] == "1"
	allday := q["a"] != "0"
	size := int(clamp(q["mem"], 0, 1<<30, bytesDefault*memShare) / memShare)
	size = max(bytesMin, min(bytesMax, size))

	_, holidays := q["hd"]
	var url string
	if holidays {
		var ok bool
		if url, ok = holidayURL(q["hd"], q["l"]); !ok {
			return 404, []byte(`{"err":404}`)
		}
		allday = true
	} else {
		url = strip(q["u"])
		if !urlPattern.MatchString(url) || utf8.RuneCountInString(url) >= 400 {
			return 400, []byte(`{"err":400}`)
		}
	}

	status, ics := fetch(url)
	if status == 200 && !strings.Contains(strings.ToUpper(head(ics, 2000)), "BEGIN:VCALENDAR") {
		status = 422
	}
	if status != 200 {
		return status, toJSON(map[string]int{"err": status})
	}
	if holidays {
		ics = noObservances(ics)
	}
	all, err := events(ics, start, end, allday)
	if err != nil {
		return 422, []byte(`{"err":422}`)
	}
	// A first page: what runs at start or begins after it. A follow-up page: what begins from start on
	var ev []entry
	for _, e := range all {
		slack := int64(0)
		if e.allDay == 1 {
			slack = alldaySlack
		}
		if (followUp && start <= e.start && e.start < end) || (!followUp && e.start < end && e.end+slack > start) {
			ev = append(ev, e)
		}
	}
	part, next := trim(ev, size)
	list := [][]any{}
	for _, e := range part {
		list = append(list, e.list())
	}
	return 200, toJSON(struct {
		E [][]any `json:"e"`
		X int64   `json:"x"`
	}{list, next})
}

// parseQuery reads the query as Python's parse_qs does: the first value of each name, empty values left out.
func parseQuery(raw string) map[string]string {
	q := map[string]string{}
	for _, pair := range strings.Split(raw, "&") {
		name, value, ok := strings.Cut(pair, "=")
		if !ok || value == "" {
			continue
		}
		name = unquote(name)
		if _, seen := q[name]; !seen {
			q[name] = unquote(value)
		}
	}
	return q
}

// unquote decodes + and %XX; a % without two hex digits after it stays as it is.
func unquote(s string) string {
	s = strings.ReplaceAll(s, "+", " ")
	var b []byte
	for i := 0; i < len(s); i++ {
		if s[i] == '%' && i+2 < len(s) {
			if n, err := strconv.ParseUint(s[i+1:i+3], 16, 8); err == nil {
				b = append(b, byte(n))
				i += 2
				continue
			}
		}
		b = append(b, s[i])
	}
	return decode(b)
}

// handle answers one request. Nothing is logged: the request holds the secret calendar address.
func handle(w http.ResponseWriter, r *http.Request) {
	status, body := 501, []byte(`{"err":501}`)
	if r.Method == http.MethodGet {
		status, body = answer(parseQuery(r.URL.RawQuery))
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", strconv.Itoa(len(body)))
	w.WriteHeader(status)
	w.Write(body)
}

// main starts the server on PORT (8080).
func main() {
	port := os.Getenv("PORT")
	if port == "" {
		port = "8080"
	}
	if _, err := strconv.Atoi(port); err != nil {
		fmt.Fprintln(os.Stderr, "PORT is not a number:", port)
		os.Exit(2)
	}
	fmt.Fprintf(os.Stderr, "Calendar - GB proxy on port %s\n", port)
	server := &http.Server{
		Addr:              ":" + port,
		Handler:           http.HandlerFunc(handle), // every path, no redirects
		ReadHeaderTimeout: 10 * time.Second,
	}
	if err := server.ListenAndServe(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
