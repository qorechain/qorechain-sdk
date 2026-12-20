package tx

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Default polling parameters for WaitForTx.
const (
	defaultWaitTimeout = 60 * time.Second
	defaultWaitPoll    = 2 * time.Second
)

// WaitOptions configures WaitForTx polling. Zero values fall back to defaults
// (60s timeout, 2s poll).
type WaitOptions struct {
	Timeout time.Duration
	Poll    time.Duration
}

// TxResult is the confirmed on-chain result of a transaction.
type TxResult struct {
	TxHash    string
	Height    int64
	Code      uint32
	Codespace string
	GasWanted int64
	GasUsed   int64
	RawLog    string
	// Raw is the full /cosmos/tx/v1beta1/txs/{hash} JSON response.
	Raw json.RawMessage
}

// TxHashHex is the transaction hash of encoded TxRaw bytes: the upper-case hex
// SHA-256 the network indexes it under. It is known before the broadcast, so a
// transaction whose broadcast failed or timed out can still be looked up.
func TxHashHex(txBytes []byte) string {
	h := sha256.Sum256(txBytes)
	return strings.ToUpper(hex.EncodeToString(h[:]))
}

// KindTxInclusionTimeout is the kind of TxInclusionTimeoutError.
const KindTxInclusionTimeout = "tx_inclusion_timeout"

// TxInclusionTimeoutError is returned when a transaction was not seen in a
// block before the wait deadline. The outcome is unknown: the transaction may
// still be included (for example after a pause of the network during an
// upgrade). Look it up later by TxHash (GetTx / WaitForTx); do not sign and
// send it again, which could pay twice.
type TxInclusionTimeoutError struct {
	// Kind is KindTxInclusionTimeout.
	Kind string
	// TxHash is the transaction hash to look up later.
	TxHash string
	// Timeout is how long the wait lasted.
	Timeout time.Duration
	// BroadcastUnconfirmed is true when the broadcast itself got no answer (a
	// connection error, timeout or 5xx), so the network may or may not have
	// received the transaction.
	BroadcastUnconfirmed bool
	// LastErr is the last error seen while polling, if any.
	LastErr error
}

func (e *TxInclusionTimeoutError) Error() string {
	msg := fmt.Sprintf("transaction %s was not seen in a block within %s; it may still be included: look it up later by its hash and do not send it again", e.TxHash, e.Timeout)
	if e.BroadcastUnconfirmed {
		msg += " (the broadcast got no answer, so the network may not have received it)"
	}
	if e.LastErr != nil {
		msg += " (last error: " + e.LastErr.Error() + ")"
	}
	return msg
}

func (e *TxInclusionTimeoutError) Unwrap() error { return e.LastErr }

// httpStatusError is an HTTP answer outside 2xx.
type httpStatusError struct {
	Status int
	msg    string
	body   string
}

func (e *httpStatusError) Error() string { return e.msg }

// isTransientError tells a failure whose outcome is unknown (a connection
// error, a timeout, an unreadable answer, 5xx, 408, 429) from a definitive
// client error (any other 4xx). While the network pauses (an upgrade), nodes
// and their proxies answer with the former.
func isTransientError(err error) bool {
	var he *httpStatusError
	if errors.As(err, &he) {
		return he.Status >= 500 || he.Status == http.StatusRequestTimeout || he.Status == http.StatusTooManyRequests
	}
	return err != nil
}

// WaitForTx polls the REST tx-by-hash endpoint until the tx is found in a block
// or the timeout elapses. A "not found yet" (HTTP 404 / NotFound) is treated as
// pending and retried; so is any answer whose outcome is unknown (a connection
// error, a timeout, 5xx, 408, 429 or an unreadable body), as during the pause
// of an upgrade. Another 4xx is returned at once. A confirmed tx with a
// non-zero delivery code is returned as a *QoreTxError; the deadline as a
// *TxInclusionTimeoutError carrying the hash.
func WaitForTx(restURL, hash string, opts WaitOptions, httpClient *http.Client) (*TxResult, error) {
	return waitForTx(restURL, hash, opts, httpClient, false)
}

func waitForTx(restURL, hash string, opts WaitOptions, httpClient *http.Client, unconfirmed bool) (*TxResult, error) {
	if httpClient == nil {
		httpClient = defaultHTTPClient
	}
	timeout := opts.Timeout
	if timeout <= 0 {
		timeout = defaultWaitTimeout
	}
	poll := opts.Poll
	if poll <= 0 {
		poll = defaultWaitPoll
	}
	deadline := time.Now().Add(timeout)
	u := fmt.Sprintf("%s/cosmos/tx/v1beta1/txs/%s", trimRightSlash(restURL), hash)
	var lastErr error
	for {
		result, found, err := fetchTxResult(u, httpClient)
		if err != nil {
			if !isTransientError(err) {
				return nil, err
			}
			lastErr = err
		} else if found {
			if result.Code != 0 {
				txErr := DecodeTxError(result.Code, result.Codespace, result.RawLog)
				txErr.TxHash = result.TxHash
				return result, txErr
			}
			return result, nil
		}
		if time.Now().After(deadline) {
			return nil, &TxInclusionTimeoutError{Kind: KindTxInclusionTimeout, TxHash: hash, Timeout: timeout,
				BroadcastUnconfirmed: unconfirmed, LastErr: lastErr}
		}
		time.Sleep(poll)
	}
}

// fetchTxResult fetches a single tx by hash; found is false for a pending
// (not-yet-included) tx.
func fetchTxResult(url string, httpClient *http.Client) (*TxResult, bool, error) {
	resp, err := httpClient.Get(url)
	if err != nil {
		return nil, false, err
	}
	defer resp.Body.Close()
	body, err := readAll(resp.Body)
	if err != nil {
		return nil, false, err
	}
	if resp.StatusCode == http.StatusNotFound {
		return nil, false, nil
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		// A NotFound may also be surfaced as a 5xx with a code; treat an explicit
		// "tx not found" body as pending.
		if containsNotFound(body) {
			return nil, false, nil
		}
		return nil, false, &httpStatusError{Status: resp.StatusCode, body: string(body),
			msg: fmt.Sprintf("get tx HTTP %d for %s: %s", resp.StatusCode, url, string(body))}
	}
	result, err := parseTxResponse(body)
	if err != nil {
		return nil, false, err
	}
	if result.TxHash == "" {
		return nil, false, nil
	}
	return result, true, nil
}

// parseTxResponse parses a /cosmos/tx/v1beta1/txs/{hash} JSON body into a
// TxResult.
func parseTxResponse(body []byte) (*TxResult, error) {
	var resp struct {
		TxResponse struct {
			TxHash    string `json:"txhash"`
			Height    string `json:"height"`
			Code      uint32 `json:"code"`
			Codespace string `json:"codespace"`
			GasWanted string `json:"gas_wanted"`
			GasUsed   string `json:"gas_used"`
			RawLog    string `json:"raw_log"`
		} `json:"tx_response"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("parse tx response: %w", err)
	}
	tr := resp.TxResponse
	height, _ := strconv.ParseInt(tr.Height, 10, 64)
	gasWanted, _ := strconv.ParseInt(tr.GasWanted, 10, 64)
	gasUsed, _ := strconv.ParseInt(tr.GasUsed, 10, 64)
	return &TxResult{
		TxHash:    tr.TxHash,
		Height:    height,
		Code:      tr.Code,
		Codespace: tr.Codespace,
		GasWanted: gasWanted,
		GasUsed:   gasUsed,
		RawLog:    tr.RawLog,
		Raw:       json.RawMessage(body),
	}, nil
}

// WithRetry runs fn up to attempts times, sleeping delay between tries, and
// returns the first success or the last error. attempts <= 0 is treated as 1.
func WithRetry(attempts int, delay time.Duration, fn func() error) error {
	if attempts <= 0 {
		attempts = 1
	}
	var lastErr error
	for i := 0; i < attempts; i++ {
		if lastErr = fn(); lastErr == nil {
			return nil
		}
		if i < attempts-1 {
			time.Sleep(delay)
		}
	}
	return lastErr
}
