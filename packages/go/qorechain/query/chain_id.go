package query

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
)

// NodeInfoPath is the REST route that reports the node's chain id
// (default_node_info.network).
const NodeInfoPath = "/cosmos/base/tendermint/v1beta1/node_info"

// ChainIDMismatchError reports a node whose chain id is not the one the
// client is configured for. Nothing should be signed for that node.
type ChainIDMismatchError struct {
	// Expected is the chain id the client is configured for.
	Expected string
	// Reported is the chain id the node reports.
	Reported string
}

func (e *ChainIDMismatchError) Error() string {
	return fmt.Sprintf("node reports chain id %q, client configured for %q", e.Reported, e.Expected)
}

// FetchChainID reads the chain id the node at restURL reports
// (NodeInfoPath, default_node_info.network). A nil httpClient uses the
// package's default client. An answer without a chain id is an error.
func FetchChainID(ctx context.Context, httpClient *http.Client, restURL string) (string, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if httpClient == nil {
		httpClient = defaultHTTPClient
	}
	u := joinURL(strings.TrimRight(strings.TrimSpace(restURL), "/"), NodeInfoPath)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", defaultUserAgent)
	resp, err := httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("node_info: %w", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return "", fmt.Errorf("node_info: reading response: %w", err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", &HTTPError{Status: resp.StatusCode, URL: u, Body: string(body)}
	}
	var answer struct {
		DefaultNodeInfo struct {
			Network string `json:"network"`
		} `json:"default_node_info"`
	}
	if err := json.Unmarshal(body, &answer); err != nil {
		return "", fmt.Errorf("node_info: unreadable answer from %s: %w", u, err)
	}
	id := strings.TrimSpace(answer.DefaultNodeInfo.Network)
	if id == "" {
		return "", fmt.Errorf("node_info: no chain id in the answer from %s", u)
	}
	return id, nil
}

// CheckChainID reads the node's chain id (FetchChainID) and compares it with
// expected. It returns nil when they are equal, a *ChainIDMismatchError when
// they differ, and another error when the node cannot be read or expected is
// empty.
func CheckChainID(ctx context.Context, httpClient *http.Client, restURL, expected string) error {
	expected = strings.TrimSpace(expected)
	if expected == "" {
		return errors.New("node_info: an expected chain id is required to check the node against")
	}
	reported, err := FetchChainID(ctx, httpClient, restURL)
	if err != nil {
		return err
	}
	if reported != expected {
		return &ChainIDMismatchError{Expected: expected, Reported: reported}
	}
	return nil
}

// ChainID is FetchChainID against this client's node.
func (c *RestClient) ChainID(ctx context.Context) (string, error) {
	return FetchChainID(ctx, c.http, c.baseURL)
}

// CheckChainID is CheckChainID against this client's node.
func (c *RestClient) CheckChainID(ctx context.Context, expected string) error {
	return CheckChainID(ctx, c.http, c.baseURL, expected)
}
