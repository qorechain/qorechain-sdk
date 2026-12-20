//! Transaction tracking: poll for inclusion, broadcast-and-wait, and retry,
//! mirroring the TS / Go SDKs.

use crate::error::{Error, Result};
use crate::tx::errors::decode_tx_error;
use crate::tx::{broadcast, BroadcastMode};
use serde_json::Value;
use std::future::Future;
use std::time::Duration;

/// Default polling timeout for [`wait_for_tx`].
pub const DEFAULT_WAIT_TIMEOUT: Duration = Duration::from_secs(60);
/// Default poll interval for [`wait_for_tx`].
pub const DEFAULT_WAIT_POLL: Duration = Duration::from_secs(2);

/// Polling options for [`wait_for_tx`]. `None` fields fall back to the defaults
/// (60s timeout, 2s poll).
#[derive(Debug, Clone, Copy, Default)]
pub struct WaitOptions {
    /// Overall timeout before giving up.
    pub timeout: Option<Duration>,
    /// The interval between polls.
    pub poll: Option<Duration>,
}

/// The confirmed on-chain result of a transaction.
#[derive(Debug, Clone)]
pub struct TxResult {
    /// The tx hash.
    pub tx_hash: String,
    /// The block height the tx was included in.
    pub height: i64,
    /// The ABCI result code (0 = success).
    pub code: u32,
    /// The error codespace (empty on success).
    pub codespace: String,
    /// Gas requested.
    pub gas_wanted: i64,
    /// Gas consumed.
    pub gas_used: i64,
    /// The chain's `raw_log` string.
    pub raw_log: String,
    /// The full `/cosmos/tx/v1beta1/txs/{hash}` JSON response.
    pub raw: Value,
}

/// The hash a node gives a transaction: the upper-case hex SHA-256 of its
/// `TxRaw` bytes. Known before broadcasting, so a broadcast whose answer was
/// lost can still be looked up.
pub fn tx_hash_of(tx_bytes: &[u8]) -> String {
    hex::encode_upper(crate::utils::sha256(tx_bytes))
}

/// Whether `err` leaves the outcome unknown rather than refused: a connection
/// error or timeout, or an HTTP 408 / 429 / 5xx answer (a node that is
/// stalled, restarting or behind a gateway, as during a chain upgrade).
pub fn is_transient_error(err: &Error) -> bool {
    match err {
        Error::Transport(_) => true,
        Error::Http { status, .. } => *status >= 500 || *status == 408 || *status == 429,
        _ => false,
    }
}

fn inclusion_timeout(hash: &str, timeout: Duration, broadcast_unconfirmed: bool) -> Error {
    let sent = if broadcast_unconfirmed {
        "the broadcast got no answer, so it may or may not have reached the network; "
    } else {
        ""
    };
    Error::Kind(crate::error::KindError {
        kind: crate::error::KIND_TX_INCLUSION_TIMEOUT,
        message: format!(
            "transaction {hash} was not seen in a block within {timeout:?}; {sent}it may still \
             be included. Look it up later by its hash (get_tx / wait_for_tx) and do not send \
             it again"
        ),
        tx_hash: Some(hash.to_string()),
    })
}

/// Polls the REST tx-by-hash endpoint until the tx is found in a block or the
/// timeout elapses.
///
/// A "not found yet" (HTTP 404 / a body mentioning "not found") is treated as
/// pending and retried. A connection error, a timeout or an HTTP 408 / 429 /
/// 5xx answer ([`is_transient_error`]), as during the short pause of a chain
/// upgrade, is "unknown" and polled again until the deadline. A confirmed tx
/// with a non-zero delivery code is returned as a [`Error::Tx`] carrying the
/// decoded [`crate::tx::QoreTxError`]. Not found by the deadline is
/// [`Error::Kind`] of kind [`crate::error::KIND_TX_INCLUSION_TIMEOUT`] carrying
/// the hash ([`Error::tx_hash`]).
pub async fn wait_for_tx(rest_url: &str, hash: &str, opts: WaitOptions) -> Result<TxResult> {
    wait_for_tx_inner(rest_url, hash, opts, false).await
}

async fn wait_for_tx_inner(
    rest_url: &str,
    hash: &str,
    opts: WaitOptions,
    broadcast_unconfirmed: bool,
) -> Result<TxResult> {
    let timeout = opts.timeout.unwrap_or(DEFAULT_WAIT_TIMEOUT);
    let poll = opts.poll.unwrap_or(DEFAULT_WAIT_POLL);
    let url = format!(
        "{}/cosmos/tx/v1beta1/txs/{hash}",
        rest_url.trim_end_matches('/')
    );
    let deadline = std::time::Instant::now() + timeout;
    let http = crate::query::default_http_client();
    loop {
        let fetched = tokio::time::timeout(
            deadline
                .saturating_duration_since(std::time::Instant::now())
                .max(Duration::from_millis(1)),
            fetch_tx_result(&http, &url),
        )
        .await
        .unwrap_or_else(|_| Err(Error::Transport("the tx lookup timed out".into())));
        match fetched {
            Ok(Some(result)) => {
                if result.code != 0 {
                    let mut err = decode_tx_error(result.code, &result.codespace, &result.raw_log)
                        .expect("non-zero code yields an error");
                    err.tx_hash = result.tx_hash.clone();
                    return Err(Error::Tx(err));
                }
                return Ok(result);
            }
            Ok(None) => {}
            // Unknown: the node may be paused (an upgrade) or unreachable.
            Err(e) if is_transient_error(&e) || matches!(e, Error::InvalidResponse(_)) => {}
            Err(e) => return Err(e),
        }
        if std::time::Instant::now() >= deadline {
            return Err(inclusion_timeout(hash, timeout, broadcast_unconfirmed));
        }
        tokio::time::sleep(poll.min(deadline.saturating_duration_since(std::time::Instant::now())))
            .await;
    }
}

/// What a sync broadcast tells about a transaction.
enum Submitted {
    /// Accepted into the mempool (or already there, code 19).
    Pending(String),
    /// No answer (connection error, timeout, 5xx): the outcome is unknown.
    Unknown(String),
}

/// Sends `tx_bytes` once in sync mode and reads the answer. A CheckTx refusal
/// is an error; "already in the mempool" (code 19) and a lost answer are
/// returned for polling, never for a second send.
async fn submit_once(rest_url: &str, tx_bytes: &[u8]) -> Result<Submitted> {
    let local = tx_hash_of(tx_bytes);
    let resp = match broadcast(rest_url, tx_bytes, BroadcastMode::Sync).await {
        Ok(r) => r,
        Err(e) if is_transient_error(&e) => return Ok(Submitted::Unknown(local)),
        Err(e) => return Err(e),
    };
    let hash = resp["tx_response"]["txhash"]
        .as_str()
        .filter(|h| !h.is_empty())
        .map(str::to_string)
        .unwrap_or(local);
    let code = resp["tx_response"]["code"].as_u64().unwrap_or(0);
    if code == 0 {
        return Ok(Submitted::Pending(hash));
    }
    let codespace = resp["tx_response"]["codespace"].as_str().unwrap_or("");
    if code == 19 && (codespace.is_empty() || codespace == "sdk") {
        return Ok(Submitted::Pending(hash));
    }
    let raw_log = resp["tx_response"]["raw_log"].as_str().unwrap_or("");
    let mut err = decode_tx_error(u32::try_from(code).unwrap_or(u32::MAX), codespace, raw_log)
        .expect("non-zero code yields an error");
    err.tx_hash = hash;
    Err(Error::Tx(err))
}

/// Broadcasts `tx_bytes` (sync mode) ONCE, then [`wait_for_tx`] on its hash.
///
/// Rides through a node pause (a chain upgrade): the hash is computed locally
/// ([`tx_hash_of`]), so when the broadcast gets no answer (a connection error,
/// a timeout, an HTTP 5xx) the transaction is looked up by hash instead of
/// being sent again; "already in the mempool" (code 19) is polled too. A
/// CheckTx refusal fails fast. Not seen in a block by the deadline is
/// [`Error::Kind`] of kind [`crate::error::KIND_TX_INCLUSION_TIMEOUT`] with the
/// hash: look it up later, do not resend.
pub async fn broadcast_and_wait(
    rest_url: &str,
    tx_bytes: &[u8],
    opts: WaitOptions,
) -> Result<TxResult> {
    match submit_once(rest_url, tx_bytes).await? {
        Submitted::Pending(hash) => wait_for_tx_inner(rest_url, &hash, opts, false).await,
        Submitted::Unknown(hash) => wait_for_tx_inner(rest_url, &hash, opts, true).await,
    }
}

/// A sync/async broadcast whose answer was lost is reported as pending under
/// the locally computed hash (with `"unconfirmed": true`), and code 19 ("tx
/// already in mempool") as pending too, so a caller that then waits for
/// inclusion polls the hash instead of sending again. Block mode and every
/// other answer are returned as [`broadcast`] returns them.
pub(crate) async fn broadcast_for_wait(
    rest_url: &str,
    tx_bytes: &[u8],
    mode: BroadcastMode,
) -> Result<Value> {
    if matches!(mode, BroadcastMode::Block) {
        return broadcast(rest_url, tx_bytes, mode).await;
    }
    match broadcast(rest_url, tx_bytes, mode).await {
        Ok(resp) => {
            let tr = &resp["tx_response"];
            let cs = tr["codespace"].as_str().unwrap_or("");
            if tr["code"].as_u64() == Some(19) && (cs.is_empty() || cs == "sdk") {
                let hash = tr["txhash"]
                    .as_str()
                    .filter(|h| !h.is_empty())
                    .map(str::to_string)
                    .unwrap_or_else(|| tx_hash_of(tx_bytes));
                return Ok(serde_json::json!({
                    "tx_response": { "txhash": hash, "code": 0, "raw_log": tr["raw_log"] },
                }));
            }
            Ok(resp)
        }
        Err(e) if is_transient_error(&e) => Ok(serde_json::json!({
            "tx_response": { "txhash": tx_hash_of(tx_bytes), "code": 0 },
            "unconfirmed": true,
        })),
        Err(e) => Err(e),
    }
}

/// Reads a REST broadcast answer: `Ok(())` when its CheckTx code is zero (or
/// absent), otherwise [`Error::Tx`] with the decoded refusal (codespace, code,
/// reason and kind from the decoder) and the transaction hash. [`broadcast`]
/// returns the answer as is; call this on it to get the typed refusal.
pub fn check_broadcast_response(resp: &Value) -> Result<()> {
    let tr = resp.get("tx_response").unwrap_or(resp);
    let code = tr.get("code").and_then(Value::as_u64).unwrap_or(0);
    if code == 0 {
        return Ok(());
    }
    let codespace = tr.get("codespace").and_then(Value::as_str).unwrap_or("");
    let raw_log = tr.get("raw_log").and_then(Value::as_str).unwrap_or("");
    let mut err = decode_tx_error(u32::try_from(code).unwrap_or(u32::MAX), codespace, raw_log)
        .expect("non-zero code yields an error");
    err.tx_hash = tr
        .get("txhash")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    Err(Error::Tx(err))
}

/// [`broadcast`], then [`check_broadcast_response`]: a CheckTx refusal is
/// [`Error::Tx`] with the decoded refusal instead of an answer to inspect.
pub async fn broadcast_checked(
    rest_url: &str,
    tx_bytes: &[u8],
    mode: BroadcastMode,
) -> Result<Value> {
    let resp = broadcast(rest_url, tx_bytes, mode).await?;
    check_broadcast_response(&resp)?;
    Ok(resp)
}

/// Runs `f` up to `attempts` times, sleeping `delay` between tries, returning the
/// first success or the last error. `attempts == 0` is treated as 1.
pub async fn with_retry<T, F, Fut>(attempts: u32, delay: Duration, mut f: F) -> Result<T>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = Result<T>>,
{
    let attempts = attempts.max(1);
    let mut last_err: Option<Error> = None;
    for i in 0..attempts {
        match f().await {
            Ok(v) => return Ok(v),
            Err(e) => {
                last_err = Some(e);
                if i + 1 < attempts {
                    tokio::time::sleep(delay).await;
                }
            }
        }
    }
    Err(last_err.expect("at least one attempt ran"))
}

/// Fetches a single tx by hash; `Ok(None)` for a pending (not-yet-included) tx.
pub(crate) async fn fetch_tx_result(http: &reqwest::Client, url: &str) -> Result<Option<TxResult>> {
    let resp = http
        .get(url)
        .header("Accept", "application/json")
        .send()
        .await?;
    let status = resp.status();
    let body = resp.text().await?;
    if status.as_u16() == 404 {
        return Ok(None);
    }
    if !status.is_success() {
        if body.to_lowercase().contains("not found") {
            return Ok(None);
        }
        return Err(Error::Http {
            status: status.as_u16(),
            url: url.to_string(),
            body,
        });
    }
    let v: Value =
        serde_json::from_str(&body).map_err(|e| Error::InvalidResponse(e.to_string()))?;
    let result = parse_tx_response(&v);
    if result.tx_hash.is_empty() {
        return Ok(None);
    }
    Ok(Some(result))
}

/// Parses a `/cosmos/tx/v1beta1/txs/{hash}` JSON value into a [`TxResult`].
pub(crate) fn parse_tx_response(v: &Value) -> TxResult {
    let tr = &v["tx_response"];
    TxResult {
        tx_hash: tr["txhash"].as_str().unwrap_or("").to_string(),
        height: str_to_i64(&tr["height"]),
        code: tr["code"].as_u64().unwrap_or(0) as u32,
        codespace: tr["codespace"].as_str().unwrap_or("").to_string(),
        gas_wanted: str_to_i64(&tr["gas_wanted"]),
        gas_used: str_to_i64(&tr["gas_used"]),
        raw_log: tr["raw_log"].as_str().unwrap_or("").to_string(),
        raw: v.clone(),
    }
}

fn str_to_i64(v: &Value) -> i64 {
    match v {
        Value::String(s) => s.parse().unwrap_or(0),
        Value::Number(n) => n.as_i64().unwrap_or(0),
        _ => 0,
    }
}
