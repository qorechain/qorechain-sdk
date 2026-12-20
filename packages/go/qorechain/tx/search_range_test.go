package tx

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
)

const tooManyText = "the query matches too many results: more than 100000 transactions; narrow it (for example with a height range)"

var heightRangeRe = regexp.MustCompile(`tx\.height>=(\d+) AND tx\.height<=(\d+)`)

// rangeServer answers with one tx per height, refuses a range wider than
// maxSpan (or any query without a range) with the node's text, and pages by
// page/limit.
func rangeServer(t *testing.T, maxSpan uint64) (*httptest.Server, *int32) {
	t.Helper()
	var calls int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&calls, 1)
		q := r.URL.Query()
		m := heightRangeRe.FindStringSubmatch(q.Get("query"))
		if !strings.HasPrefix(q.Get("query"), "message.sender='qor1abc'") {
			t.Errorf("query %q", q.Get("query"))
		}
		if m == nil {
			w.WriteHeader(http.StatusInternalServerError)
			fmt.Fprintf(w, `{"code":2,"message":%q,"details":[]}`, tooManyText)
			return
		}
		from, _ := strconv.ParseUint(m[1], 10, 64)
		to, _ := strconv.ParseUint(m[2], 10, 64)
		if to-from+1 > maxSpan {
			w.WriteHeader(http.StatusInternalServerError)
			fmt.Fprintf(w, `{"code":2,"message":%q,"details":[]}`, tooManyText)
			return
		}
		page, _ := strconv.ParseUint(q.Get("page"), 10, 64)
		limit, _ := strconv.ParseUint(q.Get("limit"), 10, 64)
		var items []string
		for h := from; h <= to; h++ {
			items = append(items, fmt.Sprintf(`{"txhash":"H%d","height":"%d","code":0}`, h, h))
		}
		total := len(items)
		start := int((page - 1) * limit)
		end := start + int(limit)
		if start > total {
			start = total
		}
		if end > total {
			end = total
		}
		fmt.Fprintf(w, `{"tx_responses":[%s],"total":"%d"}`, strings.Join(items[start:end], ","), total)
	}))
	t.Cleanup(srv.Close)
	return srv, &calls
}

func TestSearchTxsTooManyMatchesIsTyped(t *testing.T) {
	srv, _ := rangeServer(t, 10)
	_, err := SearchTxs(srv.URL, []string{"message.sender=qor1abc"}, 1, 10, nil)
	var se *SearchTooManyMatchesError
	if !errors.As(err, &se) || se.Kind != KindSearchTooManyMatches || !IsSearchTooManyMatches(err) {
		t.Fatalf("err = %v", err)
	}
	if !strings.Contains(err.Error(), "height range") || !strings.Contains(se.NodeMessage, "matches too many results") {
		t.Fatalf("message = %v", err)
	}
	if MaxSearchMatches != 100_000 {
		t.Fatal(MaxSearchMatches)
	}
}

func TestSearchTxsByHeightRange(t *testing.T) {
	srv, _ := rangeServer(t, 10)
	res, err := SearchTxsByHeightRange(srv.URL, []string{"message.sender=qor1abc"}, 5, 9, 1, 100, nil)
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Txs) != 5 || res.Txs[0].TxHash != "H5" || res.Total != 5 {
		t.Fatalf("res = %+v", res)
	}
	if got := HeightRangeQuery("message.sender='qor1abc'", 5, 9); got != "message.sender='qor1abc' AND tx.height>=5 AND tx.height<=9" {
		t.Fatal(got)
	}
	if _, err := SearchTxsByHeightRange(srv.URL, []string{"message.sender=qor1abc"}, 9, 5, 1, 100, nil); err == nil {
		t.Fatal("inverted range accepted")
	}
	if _, err := SearchTxsByHeightRange(srv.URL, []string{"message.sender=qor1abc"}, 1, 20, 1, 100, nil); !IsSearchTooManyMatches(err) {
		t.Fatalf("wide range: %v", err)
	}
}

func TestSearchTxsInHeightWindows(t *testing.T) {
	srv, _ := rangeServer(t, 7)
	var got []string
	err := SearchTxsInHeightWindows(srv.URL, []string{"message.sender=qor1abc"}, 1, 50,
		&HeightWindowOptions{WindowBlocks: 20, PageLimit: 3}, func(r *TxResult) error {
			got = append(got, r.TxHash)
			return nil
		})
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 50 || got[0] != "H1" || got[49] != "H50" {
		t.Fatalf("got %d: %v", len(got), got)
	}
	for i, h := range got {
		if h != fmt.Sprintf("H%d", i+1) {
			t.Fatalf("order at %d: %s", i, h)
		}
	}
	// A callback error stops the walk.
	stop := errors.New("stop")
	n := 0
	err = SearchTxsInHeightWindows(srv.URL, []string{"message.sender=qor1abc"}, 1, 50, nil, func(*TxResult) error {
		n++
		if n == 2 {
			return stop
		}
		return nil
	})
	if !errors.Is(err, stop) || n != 2 {
		t.Fatalf("stop: %v after %d", err, n)
	}
}

func TestSearchTxsInHeightWindowsGivesUpAtOneBlock(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
		fmt.Fprintf(w, `{"code":2,"message":%q}`, tooManyText)
	}))
	defer srv.Close()
	err := SearchTxsInHeightWindows(srv.URL, []string{"message.sender=qor1abc"}, 1, 8, &HeightWindowOptions{WindowBlocks: 8}, func(*TxResult) error { return nil })
	if !IsSearchTooManyMatches(err) {
		t.Fatalf("err = %v", err)
	}
}
