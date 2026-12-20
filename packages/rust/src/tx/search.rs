//! Transaction and block search over REST, mirroring the TS / Go SDKs.

use crate::error::{Error, Result};
use crate::tx::track::{fetch_tx_result, parse_tx_response, TxResult};

use serde_json::Value;

/// Fetches a single transaction by hash and parses it into a [`TxResult`].
/// Returns an error if the tx is not found.
pub async fn get_tx(rest_url: &str, hash: &str) -> Result<TxResult> {
    let url = format!(
        "{}/cosmos/tx/v1beta1/txs/{hash}",
        rest_url.trim_end_matches('/')
    );
    let http = crate::query::default_http_client();
    match fetch_tx_result(&http, &url).await? {
        Some(result) => Ok(result),
        None => Err(Error::InvalidResponse(format!("tx {hash} not found"))),
    }
}

/// Fetches a block by height, returning the raw JSON body.
pub async fn get_block(rest_url: &str, height: i64) -> Result<Value> {
    let url = format!(
        "{}/cosmos/base/tendermint/v1beta1/blocks/{height}",
        rest_url.trim_end_matches('/')
    );
    get_json(&url).await
}

/// Fetches the latest block, returning the raw JSON body.
pub async fn get_latest_block(rest_url: &str) -> Result<Value> {
    let url = format!(
        "{}/cosmos/base/tendermint/v1beta1/blocks/latest",
        rest_url.trim_end_matches('/')
    );
    get_json(&url).await
}

/// A page of transactions matching a [`search_txs`] query.
#[derive(Debug, Clone)]
pub struct TxSearchResult {
    /// The matched transactions.
    pub txs: Vec<TxResult>,
    /// The total number of matches across all pages, when reported.
    pub total: u64,
    /// The full `/cosmos/tx/v1beta1/txs` JSON response.
    pub raw: Value,
}

/// Queries the REST tx-search endpoint by event predicates, returning a page of
/// results.
///
/// `events` is a list of `"key=value"` predicates (e.g.
/// `"message.sender=qor1..."`). They are combined as the chain's `query`
/// parameter joined by `" AND "`. `page` is 1-based; `limit` caps the page size.
pub async fn search_txs(
    rest_url: &str,
    events: &[&str],
    page: u64,
    limit: u64,
) -> Result<TxSearchResult> {
    let query = build_event_query(events);
    if query.is_empty() {
        return Err(Error::InvalidResponse(
            "at least one event predicate is required".into(),
        ));
    }
    search_txs_with_query(rest_url, &query, page, limit, None).await
}

/// The most transactions or blocks a node's `tx_search` / `block_search`
/// matches by default from chain v3.3.0 (`max_search_matches`). A query that
/// matches more is refused; narrow it with a height range.
pub const MAX_SEARCH_MATCHES: u64 = 100_000;

/// The default window, in blocks, of [`search_txs_in_height_windows`].
pub const DEFAULT_SEARCH_WINDOW_BLOCKS: u64 = 10_000;

/// The text a node's refusal of a too broad search contains: "the query
/// matches too many results: more than 100000 transactions; narrow it (for
/// example with a height range)".
pub const SEARCH_TOO_MANY_MATCHES_TEXT: &str = "matches too many results";

/// Whether `err` is a node's refusal of a search that matches too many
/// results (kind [`crate::error::KIND_SEARCH_TOO_MANY_MATCHES`]).
pub fn is_search_too_many_matches(err: &Error) -> bool {
    err.kind() == Some(crate::error::KIND_SEARCH_TOO_MANY_MATCHES)
}

/// Maps a node answer that refuses a too broad search to
/// [`Error::Kind`] of kind [`crate::error::KIND_SEARCH_TOO_MANY_MATCHES`].
fn classify_search_refusal(body: &str) -> Option<Error> {
    if !body
        .to_ascii_lowercase()
        .contains(SEARCH_TOO_MANY_MATCHES_TEXT)
    {
        return None;
    }
    Some(Error::Kind(crate::error::KindError::new(
        crate::error::KIND_SEARCH_TOO_MANY_MATCHES,
        format!(
            "the node refuses a search matching more than {MAX_SEARCH_MATCHES} transactions or \
             blocks; pass a height range (search_txs_by_height_range) or walk the span in \
             windows (search_txs_in_height_windows). Node answer: {}",
            body.trim()
        ),
    )))
}

/// `query AND tx.height>=from AND tx.height<=to`: a tx-search query bounded to
/// a height range (both ends included). An empty `query` gives the range alone.
pub fn height_range_query(query: &str, from_height: u64, to_height: u64) -> String {
    let range = format!("tx.height>={from_height} AND tx.height<={to_height}");
    if query.trim().is_empty() {
        range
    } else {
        format!("{} AND {range}", query.trim())
    }
}

/// Searches transactions with a raw query string (predicates joined with
/// `" AND "`). `order_by` is `"ORDER_BY_ASC"`, `"ORDER_BY_DESC"` or `None` for
/// the node default. A refusal of a too broad query is [`Error::Kind`] of kind
/// [`crate::error::KIND_SEARCH_TOO_MANY_MATCHES`].
pub async fn search_txs_with_query(
    rest_url: &str,
    query: &str,
    page: u64,
    limit: u64,
    order_by: Option<&str>,
) -> Result<TxSearchResult> {
    let page = if page == 0 { 1 } else { page };
    let limit = if limit == 0 { 100 } else { limit };
    if query.trim().is_empty() {
        return Err(Error::InvalidResponse(
            "at least one event predicate is required".into(),
        ));
    }
    let http = crate::query::default_http_client();
    let mut params: Vec<(&str, String)> = vec![
        ("query", query.to_string()),
        ("page", page.to_string()),
        ("limit", limit.to_string()),
    ];
    if let Some(o) = order_by {
        params.push(("order_by", o.to_string()));
    }
    let resp = http
        .get(format!(
            "{}/cosmos/tx/v1beta1/txs",
            rest_url.trim_end_matches('/')
        ))
        .header("Accept", "application/json")
        .query(&params)
        .send()
        .await?;
    let status = resp.status();
    let url = resp.url().to_string();
    let body = resp.text().await?;
    if !status.is_success() {
        if let Some(e) = classify_search_refusal(&body) {
            return Err(e);
        }
        return Err(Error::Http {
            status: status.as_u16(),
            url,
            body,
        });
    }
    let v: Value =
        serde_json::from_str(&body).map_err(|e| Error::InvalidResponse(e.to_string()))?;
    Ok(parse_tx_search(v))
}

/// [`search_txs`] bounded to the heights `from_height..=to_height`
/// (`... AND tx.height>=from AND tx.height<=to`), oldest first. From chain
/// v3.3.0 a node refuses a search matching more than [`MAX_SEARCH_MATCHES`];
/// a height range keeps a query under it and is much cheaper for the node.
pub async fn search_txs_by_height_range(
    rest_url: &str,
    events: &[&str],
    from_height: u64,
    to_height: u64,
    page: u64,
    limit: u64,
) -> Result<TxSearchResult> {
    if from_height > to_height {
        return Err(Error::InvalidInput(format!(
            "from_height {from_height} is above to_height {to_height}"
        )));
    }
    let query = height_range_query(&build_event_query(events), from_height, to_height);
    search_txs_with_query(rest_url, &query, page, limit, Some("ORDER_BY_ASC")).await
}

/// Every transaction matching `events` between `from_height` and `to_height`
/// (both included), oldest first: walks the span in windows of
/// `window_blocks` (default [`DEFAULT_SEARCH_WINDOW_BLOCKS`]) and reads each
/// window page by page (100 per page). A window the node refuses as too broad
/// is halved and asked again, down to one block; a single block that is still
/// refused returns the refusal.
pub async fn search_txs_in_height_windows(
    rest_url: &str,
    events: &[&str],
    from_height: u64,
    to_height: u64,
    window_blocks: Option<u64>,
) -> Result<Vec<TxResult>> {
    if from_height > to_height {
        return Err(Error::InvalidInput(format!(
            "from_height {from_height} is above to_height {to_height}"
        )));
    }
    const PAGE: u64 = 100;
    let mut window = window_blocks.unwrap_or(DEFAULT_SEARCH_WINDOW_BLOCKS).max(1);
    let mut out = Vec::new();
    let mut start = from_height;
    loop {
        let end = start.saturating_add(window - 1).min(to_height);
        let mut window_txs = Vec::new();
        let mut page = 1;
        let refused = loop {
            match search_txs_by_height_range(rest_url, events, start, end, page, PAGE).await {
                Ok(r) => {
                    let n = r.txs.len() as u64;
                    window_txs.extend(r.txs);
                    if n < PAGE || (r.total > 0 && window_txs.len() as u64 >= r.total) {
                        break None;
                    }
                    page += 1;
                }
                Err(e) if is_search_too_many_matches(&e) => break Some(e),
                Err(e) => return Err(e),
            }
        };
        if let Some(e) = refused {
            if window == 1 {
                return Err(e);
            }
            window = (window / 2).max(1);
            continue;
        }
        out.extend(window_txs);
        if end >= to_height {
            return Ok(out);
        }
        start = end + 1;
    }
}

/// Joins event predicates into the chain's tx-search query string.
///
/// Each `"key=value"` predicate gets its value single-quoted (values already
/// quoted are left as-is). Predicates without `"="` are passed through verbatim
/// (allowing pre-built expressions). Empty predicates are skipped.
pub fn build_event_query(events: &[&str]) -> String {
    let mut parts: Vec<String> = Vec::with_capacity(events.len());
    for e in events {
        let e = e.trim();
        if e.is_empty() {
            continue;
        }
        match e.split_once('=') {
            Some((key, value)) => {
                let value = value.trim();
                let quoted = if value.starts_with('\'') || value.starts_with('"') {
                    value.to_string()
                } else {
                    format!("'{value}'")
                };
                parts.push(format!("{}={}", key.trim(), quoted));
            }
            None => parts.push(e.to_string()),
        }
    }
    parts.join(" AND ")
}

fn parse_tx_search(v: Value) -> TxSearchResult {
    let mut txs = Vec::new();
    if let Some(arr) = v["tx_responses"].as_array() {
        for entry in arr {
            // Wrap each TxResponse so parse_tx_response can read the envelope.
            let wrapped = serde_json::json!({ "tx_response": entry });
            txs.push(parse_tx_response(&wrapped));
        }
    }
    let total = match (&v["total"], &v["pagination"]["total"]) {
        (Value::String(s), _) if !s.is_empty() => s.parse().unwrap_or(0),
        (_, Value::String(s)) if !s.is_empty() => s.parse().unwrap_or(0),
        _ => 0,
    };
    TxSearchResult { txs, total, raw: v }
}

async fn get_json(url: &str) -> Result<Value> {
    let http = crate::query::default_http_client();
    let resp = http
        .get(url)
        .header("Accept", "application/json")
        .send()
        .await?;
    let status = resp.status();
    let body = resp.text().await?;
    if !status.is_success() {
        return Err(Error::Http {
            status: status.as_u16(),
            url: url.to_string(),
            body,
        });
    }
    serde_json::from_str(&body).map_err(|e| Error::InvalidResponse(e.to_string()))
}
