package tx

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

var rideTxBytes = []byte("signed tx bytes")

func rideHash() string {
	h := sha256.Sum256(rideTxBytes)
	return strings.ToUpper(hex.EncodeToString(h[:]))
}

// haltServer pauses (503, or a dropped connection) for the first pausedPolls
// tx lookups, then reports the tx in a block. posts counts broadcasts.
type haltServer struct {
	srv         *httptest.Server
	posts       int32
	gets        int32
	pausedPolls int32
	postStatus  int    // status for the broadcast; 0 = 200 with postBody
	postBody    string // broadcast answer for a 200
	dropPost    bool   // drop the broadcast connection
	never       bool   // never report the tx
	mu          sync.Mutex
}

func newHaltServer(t *testing.T, h *haltServer) *haltServer {
	t.Helper()
	h.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			atomic.AddInt32(&h.posts, 1)
			if h.dropPost {
				hijackClose(w)
				return
			}
			if h.postStatus != 0 {
				w.WriteHeader(h.postStatus)
				_, _ = w.Write([]byte("upstream unavailable"))
				return
			}
			_, _ = w.Write([]byte(h.postBody))
			return
		}
		n := atomic.AddInt32(&h.gets, 1)
		if !strings.HasSuffix(r.URL.Path, "/"+rideHash()) {
			t.Errorf("polled %s, want the local hash", r.URL.Path)
		}
		if h.never || n <= h.pausedPolls {
			switch n % 3 {
			case 0:
				hijackClose(w)
			case 1:
				w.WriteHeader(http.StatusServiceUnavailable)
				_, _ = w.Write([]byte("<html>maintenance</html>"))
			default:
				w.WriteHeader(http.StatusNotFound)
				_, _ = w.Write([]byte(`{"code":5,"message":"tx not found"}`))
			}
			return
		}
		fmt.Fprintf(w, `{"tx_response":{"txhash":%q,"height":"4881502","code":0}}`, rideHash())
	}))
	t.Cleanup(h.srv.Close)
	return h
}

func hijackClose(w http.ResponseWriter) {
	conn, _, err := w.(http.Hijacker).Hijack()
	if err == nil {
		_ = conn.Close()
	}
}

var fastWait = WaitOptions{Timeout: 3 * time.Second, Poll: 10 * time.Millisecond}

func TestTxHashHex(t *testing.T) {
	if TxHashHex(rideTxBytes) != rideHash() {
		t.Fatal(TxHashHex(rideTxBytes))
	}
}

func TestWaitForTxRidesThroughAHalt(t *testing.T) {
	h := newHaltServer(t, &haltServer{pausedPolls: 9})
	res, err := WaitForTx(h.srv.URL, rideHash(), fastWait, nil)
	if err != nil || res.Height != 4881502 {
		t.Fatalf("res %+v, err %v", res, err)
	}
	if h.gets < 10 {
		t.Fatalf("only %d polls", h.gets)
	}
}

func TestWaitForTxTimeoutIsTypedWithHash(t *testing.T) {
	h := newHaltServer(t, &haltServer{never: true})
	_, err := WaitForTx(h.srv.URL, rideHash(), WaitOptions{Timeout: 200 * time.Millisecond, Poll: 10 * time.Millisecond}, nil)
	var te *TxInclusionTimeoutError
	if !errors.As(err, &te) || te.Kind != KindTxInclusionTimeout || te.TxHash != rideHash() {
		t.Fatalf("err = %v", err)
	}
	if !strings.Contains(err.Error(), rideHash()) || !strings.Contains(err.Error(), "do not send it again") {
		t.Fatalf("message = %v", err)
	}
}

func TestWaitForTxDefinitiveClientErrorStops(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"code":3,"message":"invalid tx hash"}`))
	}))
	defer srv.Close()
	_, err := WaitForTx(srv.URL, "zz", fastWait, nil)
	if err == nil || errors.As(err, new(*TxInclusionTimeoutError)) || !strings.Contains(err.Error(), "400") {
		t.Fatalf("err = %v", err)
	}
}

func okBroadcastBody(code int, log string) string {
	return fmt.Sprintf(`{"tx_response":{"txhash":%q,"code":%d,"codespace":"sdk","raw_log":%q}}`, rideHash(), code, log)
}

func TestBroadcastAndWaitPollsAfterAFailedPost(t *testing.T) {
	for name, h := range map[string]*haltServer{
		"503":        {postStatus: http.StatusServiceUnavailable, pausedPolls: 4},
		"502":        {postStatus: http.StatusBadGateway, pausedPolls: 2},
		"dropped":    {dropPost: true, pausedPolls: 4},
		"in mempool": {postBody: okBroadcastBody(19, "tx already in mempool"), pausedPolls: 3},
		"accepted":   {postBody: okBroadcastBody(0, ""), pausedPolls: 5},
	} {
		h = newHaltServer(t, h)
		res, err := BroadcastAndWait(BroadcastAndWaitParams{RestURL: h.srv.URL, TxBytes: rideTxBytes, Mode: BroadcastSync, Wait: fastWait})
		if err != nil || res.TxHash != rideHash() {
			t.Fatalf("%s: res %+v, err %v", name, res, err)
		}
		if h.posts != 1 {
			t.Fatalf("%s: %d broadcasts, want exactly 1", name, h.posts)
		}
	}
}

func TestBroadcastAndWaitTimeoutAfterFailedPostCarriesHash(t *testing.T) {
	h := newHaltServer(t, &haltServer{postStatus: http.StatusServiceUnavailable, never: true})
	_, err := BroadcastAndWait(BroadcastAndWaitParams{RestURL: h.srv.URL, TxBytes: rideTxBytes, Mode: BroadcastSync,
		Wait: WaitOptions{Timeout: 150 * time.Millisecond, Poll: 10 * time.Millisecond}})
	var te *TxInclusionTimeoutError
	if !errors.As(err, &te) || te.TxHash != rideHash() || !te.BroadcastUnconfirmed {
		t.Fatalf("err = %v", err)
	}
	if h.posts != 1 {
		t.Fatalf("%d broadcasts", h.posts)
	}
}

func TestBroadcastAndWaitCheckTxRefusalIsReturned(t *testing.T) {
	h := newHaltServer(t, &haltServer{postBody: okBroadcastBody(5, "insufficient funds")})
	_, err := BroadcastAndWait(BroadcastAndWaitParams{RestURL: h.srv.URL, TxBytes: rideTxBytes, Mode: BroadcastSync, Wait: fastWait})
	var qe *QoreTxError
	if !errors.As(err, &qe) || qe.Code != 5 {
		t.Fatalf("err = %v", err)
	}
	if h.gets != 0 {
		t.Fatalf("polled %d times after a refusal", h.gets)
	}
	// A client error on the broadcast itself is definitive too.
	h4 := newHaltServer(t, &haltServer{postStatus: http.StatusBadRequest})
	if _, err := BroadcastAndWait(BroadcastAndWaitParams{RestURL: h4.srv.URL, TxBytes: rideTxBytes, Mode: BroadcastSync, Wait: fastWait}); err == nil ||
		errors.As(err, new(*TxInclusionTimeoutError)) {
		t.Fatalf("400: %v", err)
	}
}

func TestBroadcastAndWaitConnectionRefused(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	_ = l.Close()
	_, err = BroadcastAndWait(BroadcastAndWaitParams{RestURL: "http://" + addr, TxBytes: rideTxBytes, Mode: BroadcastSync,
		Wait: WaitOptions{Timeout: 100 * time.Millisecond, Poll: 10 * time.Millisecond}})
	var te *TxInclusionTimeoutError
	if !errors.As(err, &te) || te.TxHash != rideHash() {
		t.Fatalf("err = %v", err)
	}
}
