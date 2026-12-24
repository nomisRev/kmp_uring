// Go's net/http against the server: HTTP/1.1 and h2c, and both over TLS. One line a check, "ok" or "FAIL"; it exits
// with 1 after a failure. Run by interop.sh in the Go image, with its standard library alone.
package main

import (
	"bytes"
	"crypto/rand"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"os"
	"strings"
	"sync"
	"time"
)

var failed bool

func check(name string, ok bool, format string, args ...any) {
	if ok {
		fmt.Printf("ok   go %s\n", name)
	} else {
		failed = true
		fmt.Printf("FAIL go %s: %s\n", name, fmt.Sprintf(format, args...))
	}
}

type result struct {
	status, major int
	body          []byte
	trailer       http.Header
	err           error
}

func (r result) String() string {
	if r.err != nil {
		return r.err.Error()
	}
	body := r.body
	if len(body) > 40 {
		body = body[:40]
	}
	return fmt.Sprintf("%d HTTP/%d %q", r.status, r.major, body)
}

func do(c *http.Client, method, url string, body io.Reader, header http.Header, trace *httptrace.ClientTrace) result {
	req, err := http.NewRequest(method, url, body)
	if err != nil {
		return result{err: err}
	}
	for k, v := range header {
		req.Header[k] = v
	}
	if trace != nil {
		req = req.WithContext(httptrace.WithClientTrace(req.Context(), trace))
	}
	resp, err := c.Do(req)
	if err != nil {
		return result{err: err}
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	return result{resp.StatusCode, resp.ProtoMajor, b, resp.Trailer, err}
}

func main() {
	var large bytes.Buffer
	for i := 0; i < 1<<19; i++ {
		fmt.Fprintf(&large, "%08d\n", i)
	}
	body := make([]byte, 1<<20)
	rand.Read(body)
	targets := []struct {
		name, base string
		major      int
		protocols  func(*http.Protocols)
	}{
		{"HTTP/1.1", "http://uring:8080", 1, func(p *http.Protocols) { p.SetHTTP1(true) }},
		{"h2c", "http://uring:8080", 2, func(p *http.Protocols) { p.SetUnencryptedHTTP2(true) }},
		{"HTTP/1.1 over TLS", "https://uring:8443", 1, func(p *http.Protocols) { p.SetHTTP1(true) }},
		{"HTTP/2 over TLS", "https://uring:8443", 2, func(p *http.Protocols) { p.SetHTTP2(true) }},
	}
	for _, t := range targets {
		protocols := new(http.Protocols)
		t.protocols(protocols)
		c := &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{
			Protocols:             protocols,
			TLSClientConfig:       &tls.Config{InsecureSkipVerify: true},
			ExpectContinueTimeout: 5 * time.Second,
			MaxIdleConnsPerHost:   100,
		}}
		ok := func(r result, want string) bool {
			return r.err == nil && r.status == 200 && r.major == t.major && string(r.body) == want
		}
		r := do(c, "GET", t.base+"/plaintext", nil, nil, nil)
		check(t.name+" GET", ok(r, "Hello, World!"), "%v", r)
		r = do(c, "HEAD", t.base+"/plaintext", nil, nil, nil)
		check(t.name+" HEAD", ok(r, ""), "%v", r)
		r = do(c, "POST", t.base+"/echo", bytes.NewReader(body), nil, nil)
		check(t.name+" upload", ok(r, string(body)), "%v", r)
		// Of a length the client does not know: chunked over HTTP/1.1.
		r = do(c, "POST", t.base+"/echo", io.NopCloser(bytes.NewReader(body)), nil, nil)
		check(t.name+" upload without length", ok(r, string(body)), "%v", r)
		r = do(c, "POST", t.base+"/echo", bytes.NewReader(body), http.Header{"Expect": {"100-continue"}}, nil)
		check(t.name+" 100-continue", ok(r, string(body)), "%v", r)
		r = do(c, "POST", t.base+"/echo", bytes.NewReader(make([]byte, 2<<20)), nil, nil)
		check(t.name+" too large", r.err == nil && r.status == 413, "%v", r)
		r = do(c, "GET", t.base+"/stream", nil, nil, nil)
		check(t.name+" streamed", ok(r, "part\npart\npart\n") && r.trailer.Get("X-Parts") == "3", "%v, trailers %v", r, r.trailer)
		r = do(c, "GET", t.base+"/large", nil, nil, nil)
		check(t.name+" large", ok(r, large.String()), "%v", r)

		// Twice 50 at once: the second 50 take connections the first left, and HTTP/2 needs one.
		var mu sync.Mutex
		conns := map[net.Conn]bool{}
		trace := &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
			mu.Lock()
			conns[info.Conn] = true
			mu.Unlock()
		}}
		var failures []string
		for round := 0; round < 2; round++ {
			var wg sync.WaitGroup
			for i := 0; i < 50; i++ {
				wg.Add(1)
				go func() {
					defer wg.Done()
					if r := do(c, "GET", t.base+"/sleep", nil, nil, trace); !ok(r, "slept") {
						mu.Lock()
						failures = append(failures, r.String())
						mu.Unlock()
					}
				}()
			}
			wg.Wait()
		}
		most := 50
		if t.major == 2 {
			most = 1
		}
		check(t.name+" 50 at once, twice", len(failures) == 0 && len(conns) <= most, "%d connections, failures %s",
			len(conns), strings.Join(failures, "; "))
		c.CloseIdleConnections()
	}
	if failed {
		os.Exit(1)
	}
}
