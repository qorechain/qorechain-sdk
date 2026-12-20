package tx

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

// GetTx fetches a single transaction by hash from the REST endpoint and parses
// it into a TxResult. It returns an error if the tx is not found.
func GetTx(restURL, hash string, httpClient *http.Client) (*TxResult, error) {
	if httpClient == nil {
		httpClient = defaultHTTPClient
	}
	u := fmt.Sprintf("%s/cosmos/tx/v1beta1/txs/%s", trimRightSlash(restURL), hash)
	result, found, err := fetchTxResult(u, httpClient)
	if err != nil {
		return nil, err
	}
	if !found {
		return nil, fmt.Errorf("tx %s not found", hash)
	}
	return result, nil
}

// GetBlock fetches a block by height from the REST endpoint, returning the raw
// JSON body.
func GetBlock(restURL string, height int64, httpClient *http.Client) (json.RawMessage, error) {
	u := fmt.Sprintf("%s/cosmos/base/tendermint/v1beta1/blocks/%d", trimRightSlash(restURL), height)
	return getJSON(u, httpClient)
}

// GetLatestBlock fetches the latest block from the REST endpoint, returning the
// raw JSON body.
func GetLatestBlock(restURL string, httpClient *http.Client) (json.RawMessage, error) {
	u := trimRightSlash(restURL) + "/cosmos/base/tendermint/v1beta1/blocks/latest"
	return getJSON(u, httpClient)
}

// TxSearchResult is a page of transactions matching a SearchTxs query.
type TxSearchResult struct {
	// Txs are the matched transactions (raw_log/code parsed into TxResult).
	Txs []*TxResult
	// Total is the total number of matches across all pages, when reported.
	Total uint64
	// Raw is the full /cosmos/tx/v1beta1/txs JSON response.
	Raw json.RawMessage
}

// SearchTxs queries the REST tx-search endpoint by event predicates, returning a
// page of results.
//
// events is a list of "key=value" predicates (e.g.
// "message.sender=qor1...", "transfer.recipient=qor1..."). They are combined as
// the chain's `query` parameter joined by " AND ". page is 1-based; limit caps
// the page size.
func SearchTxs(restURL string, events []string, page, limit uint64, httpClient *http.Client) (*TxSearchResult, error) {
	if page == 0 {
		page = 1
	}
	if limit == 0 {
		limit = 100
	}
	query := BuildEventQuery(events)
	if query == "" {
		return nil, fmt.Errorf("at least one event predicate is required")
	}
	return searchTxsQuery(restURL, query, page, limit, "", httpClient)
}

func searchTxsQuery(restURL, query string, page, limit uint64, orderBy string, httpClient *http.Client) (*TxSearchResult, error) {
	q := url.Values{}
	q.Set("query", query)
	q.Set("page", strconv.FormatUint(page, 10))
	q.Set("limit", strconv.FormatUint(limit, 10))
	if orderBy != "" {
		q.Set("order_by", orderBy)
	}
	u := trimRightSlash(restURL) + "/cosmos/tx/v1beta1/txs?" + q.Encode()
	body, err := getJSON(u, httpClient)
	if err != nil {
		return nil, asSearchError(err)
	}
	return parseTxSearch(body)
}

// MaxSearchMatches is the default bound a node applies to tx_search and
// block_search from chain v3.3.0: a query matching more transactions or blocks
// is refused (a node operator may set another bound).
const MaxSearchMatches = 100_000

// KindSearchTooManyMatches is the kind of SearchTooManyMatchesError.
const KindSearchTooManyMatches = "search_too_many_matches"

// SearchTooManyMatchesError is returned when the node refuses a search whose
// query matches more transactions or blocks than its bound (MaxSearchMatches
// by default). Pass a height range (SearchTxsByHeightRange) or walk the
// history in windows (SearchTxsInHeightWindows).
type SearchTooManyMatchesError struct {
	// Kind is KindSearchTooManyMatches.
	Kind string
	// NodeMessage is the node's answer.
	NodeMessage string
}

func (e *SearchTooManyMatchesError) Error() string {
	return "the node refuses a search matching more than its bound of transactions or blocks (100,000 by default); " +
		"pass a height range (SearchTxsByHeightRange) or walk the history with SearchTxsInHeightWindows (node: " + e.NodeMessage + ")"
}

// IsSearchTooManyMatches reports whether err is a *SearchTooManyMatchesError.
func IsSearchTooManyMatches(err error) bool {
	var se *SearchTooManyMatchesError
	return errors.As(err, &se)
}

func asSearchError(err error) error {
	if err != nil && strings.Contains(strings.ToLower(err.Error()), "matches too many results") {
		return &SearchTooManyMatchesError{Kind: KindSearchTooManyMatches, NodeMessage: err.Error()}
	}
	return err
}

// HeightRangeQuery appends the inclusive height range [from, to] to a
// tx-search query: query AND tx.height>=from AND tx.height<=to.
func HeightRangeQuery(query string, from, to uint64) string {
	r := fmt.Sprintf("tx.height>=%d AND tx.height<=%d", from, to)
	if strings.TrimSpace(query) == "" {
		return r
	}
	return query + " AND " + r
}

// SearchTxsByHeightRange is SearchTxs restricted to the blocks from..to
// (inclusive), ordered by height ascending. A height range keeps a search
// under the node's match bound and is much cheaper for the node.
func SearchTxsByHeightRange(restURL string, events []string, from, to, page, limit uint64, httpClient *http.Client) (*TxSearchResult, error) {
	if from == 0 || to < from {
		return nil, fmt.Errorf("invalid height range %d..%d: need 1 <= from <= to", from, to)
	}
	if page == 0 {
		page = 1
	}
	if limit == 0 {
		limit = 100
	}
	query := BuildEventQuery(events)
	if query == "" {
		return nil, fmt.Errorf("at least one event predicate is required")
	}
	return searchTxsQuery(restURL, HeightRangeQuery(query, from, to), page, limit, "ORDER_BY_ASC", httpClient)
}

// HeightWindowOptions tune SearchTxsInHeightWindows. The zero value is valid.
type HeightWindowOptions struct {
	// WindowBlocks is the first window's size in blocks (default 10,000). A
	// window the node refuses as too many matches is halved, down to 1 block.
	WindowBlocks uint64
	// PageLimit is the page size (default 100).
	PageLimit uint64
	// HTTPClient is the HTTP client (nil uses the shared default).
	HTTPClient *http.Client
}

// SearchTxsInHeightWindows walks the blocks from..to (inclusive) in height
// windows and calls fn for every matching transaction, in height order. It
// pages through each window, and halves a window the node refuses as matching
// too many results (returning *SearchTooManyMatchesError only when a single
// block is still too many). An error from fn stops the walk and is returned.
func SearchTxsInHeightWindows(restURL string, events []string, from, to uint64, opts *HeightWindowOptions, fn func(*TxResult) error) error {
	var o HeightWindowOptions
	if opts != nil {
		o = *opts
	}
	if o.WindowBlocks == 0 {
		o.WindowBlocks = 10_000
	}
	if o.PageLimit == 0 {
		o.PageLimit = 100
	}
	if from == 0 || to < from {
		return fmt.Errorf("invalid height range %d..%d: need 1 <= from <= to", from, to)
	}
	window := o.WindowBlocks
	for start := from; start <= to; {
		end := to
		if window-1 < to-start {
			end = start + window - 1
		}
		seen, done, err := uint64(0), false, error(nil)
		for page := uint64(1); !done; page++ {
			var res *TxSearchResult
			res, err = SearchTxsByHeightRange(restURL, events, start, end, page, o.PageLimit, o.HTTPClient)
			if err != nil {
				break
			}
			for _, r := range res.Txs {
				if ferr := fn(r); ferr != nil {
					return ferr
				}
			}
			seen += uint64(len(res.Txs))
			done = len(res.Txs) == 0 || uint64(len(res.Txs)) < o.PageLimit || (res.Total > 0 && seen >= res.Total)
		}
		if err != nil {
			if IsSearchTooManyMatches(err) && seen == 0 && end > start {
				window = (end - start + 1) / 2
				continue
			}
			return err
		}
		if end == to {
			break
		}
		start = end + 1
	}
	return nil
}

// BuildEventQuery joins event predicates into the chain's tx-search query
// string. Each predicate of the form "key=value" gets its value quoted; values
// already quoted are left as-is. Predicates without "=" are passed through
// verbatim (allowing pre-built expressions).
func BuildEventQuery(events []string) string {
	parts := make([]string, 0, len(events))
	for _, e := range events {
		e = strings.TrimSpace(e)
		if e == "" {
			continue
		}
		key, value, ok := strings.Cut(e, "=")
		if !ok {
			parts = append(parts, e)
			continue
		}
		value = strings.TrimSpace(value)
		if !strings.HasPrefix(value, "'") && !strings.HasPrefix(value, "\"") {
			value = "'" + value + "'"
		}
		parts = append(parts, strings.TrimSpace(key)+"="+value)
	}
	return strings.Join(parts, " AND ")
}

func parseTxSearch(body []byte) (*TxSearchResult, error) {
	var resp struct {
		TxResponses []json.RawMessage `json:"tx_responses"`
		Total       string            `json:"total"`
		Pagination  struct {
			Total string `json:"total"`
		} `json:"pagination"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("parse tx search: %w", err)
	}
	out := &TxSearchResult{Raw: json.RawMessage(body)}
	for _, raw := range resp.TxResponses {
		// Each entry is a TxResponse object; wrap it so parseTxResponse can read
		// the "tx_response" envelope it expects.
		wrapped := append(append([]byte(`{"tx_response":`), raw...), '}')
		result, err := parseTxResponse(wrapped)
		if err != nil {
			return nil, err
		}
		out.Txs = append(out.Txs, result)
	}
	total := resp.Total
	if total == "" {
		total = resp.Pagination.Total
	}
	if total != "" {
		out.Total, _ = strconv.ParseUint(total, 10, 64)
	}
	return out, nil
}

// --- small shared HTTP helpers ---

func getJSON(u string, httpClient *http.Client) (json.RawMessage, error) {
	if httpClient == nil {
		httpClient = defaultHTTPClient
	}
	resp, err := httpClient.Get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	body, err := readAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("GET HTTP %d for %s: %s", resp.StatusCode, u, string(body))
	}
	return json.RawMessage(body), nil
}

func trimRightSlash(s string) string { return strings.TrimRight(s, "/") }

func readAll(r io.Reader) ([]byte, error) { return io.ReadAll(r) }

func containsNotFound(body []byte) bool {
	return strings.Contains(strings.ToLower(string(body)), "not found")
}
