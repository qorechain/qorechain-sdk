//! Native + QoreChain REST (LCD) read client.

use crate::error::{Error, Result};
use crate::query::DEFAULT_USER_AGENT;
use serde_json::Value;

/// A Native + QoreChain REST read client.
#[derive(Debug, Clone)]
pub struct RestClient {
    base_url: String,
    http: reqwest::Client,
}

impl RestClient {
    /// Creates a `RestClient` for the given base URL using a fresh HTTP client
    /// (30 s request timeout, 10 s connect timeout).
    pub fn new(base_url: impl Into<String>) -> Self {
        Self::with_client(base_url, super::default_http_client())
    }

    /// Creates a `RestClient` for the given base URL using the supplied HTTP
    /// client (e.g. one shared across the SDK).
    pub fn with_client(base_url: impl Into<String>, http: reqwest::Client) -> Self {
        let base = base_url.into();
        Self {
            base_url: base.trim_end_matches('/').to_string(),
            http,
        }
    }

    /// The configured base URL (without a trailing slash).
    pub fn base_url(&self) -> &str {
        &self.base_url
    }

    fn join(&self, path: &str) -> String {
        format!("{}/{}", self.base_url, path.trim_start_matches('/'))
    }

    /// Generic GET escape hatch for any documented REST route. The response body
    /// is parsed into a [`serde_json::Value`].
    pub async fn get(&self, path: &str, query: &[(&str, &str)]) -> Result<Value> {
        let url = self.join(path);
        let mut req = self
            .http
            .get(&url)
            .header("Accept", "application/json")
            .header("User-Agent", DEFAULT_USER_AGENT);
        let filtered: Vec<(&str, &str)> = query
            .iter()
            .copied()
            .filter(|(_, v)| !v.is_empty())
            .collect();
        if !filtered.is_empty() {
            req = req.query(&filtered);
        }
        let resp = req.send().await?;
        let status = resp.status();
        let body = resp.text().await?;
        if !status.is_success() {
            return Err(Error::Http {
                status: status.as_u16(),
                url,
                body,
            });
        }
        serde_json::from_str(&body).map_err(|e| Error::InvalidResponse(e.to_string()))
    }

    /// Returns all balances for a Native account.
    pub async fn get_all_balances(&self, address: &str) -> Result<Value> {
        self.get(&format!("/cosmos/bank/v1beta1/balances/{address}"), &[])
            .await
    }

    /// Returns the AI engine statistics.
    pub async fn get_ai_stats(&self) -> Result<Value> {
        self.get("/qorechain/ai/v1/stats", &[]).await
    }

    /// Returns the queried node's fee advice for the given urgency (`"fast"`,
    /// `"normal"`, `"slow"`), from `/qorechain/ai/v1/node/fee_estimate`.
    ///
    /// The answer is node-local advice (it says `"node_local": true`), not a
    /// network-wide value, for example
    /// `{"suggested_fee":"500uqor","estimated_blocks":"3",...,"node_local":true}`.
    /// Size real fees with simulation ([`crate::tx::estimate_fee`]) or the
    /// static fee ([`crate::client::Fees::estimate`]).
    pub async fn get_fee_estimate(&self, urgency: &str) -> Result<Value> {
        self.get(
            "/qorechain/ai/v1/node/fee_estimate",
            &[("urgency", urgency)],
        )
        .await
    }

    /// Returns the supported bridge chains.
    pub async fn get_bridge_chains(&self) -> Result<Value> {
        self.get("/qorechain/bridge/v1/chains", &[]).await
    }

    /// Returns the PQC account record for an address.
    pub async fn get_pqc_account(&self, address: &str) -> Result<Value> {
        // Singular: the chain's route. Answers {"found": bool, "account": ...}.
        self.get(&format!("/qorechain/pqc/v1/account/{address}"), &[])
            .await
    }

    /// Returns the raw `evm_window` status for an address (chain v3.2.0).
    ///
    /// Answers `200` with `found: false` when no window is stored, so it is safe
    /// to poll. [`crate::evm_window::get_evm_window`] parses the payload into a
    /// typed [`EvmWindowStatus`](crate::evm_window::EvmWindowStatus) with exact
    /// integers.
    pub async fn get_pqc_evm_window(&self, address: &str) -> Result<Value> {
        self.get(&format!("/qorechain/pqc/v1/evm_window/{address}"), &[])
            .await
    }

    /// Returns the reputation record for a validator address, from
    /// `/qorechain/reputation/v1/validator/{address}` (answers
    /// `{"reputation": {...}}`).
    pub async fn get_reputation(&self, validator_address: &str) -> Result<Value> {
        self.get(
            &format!("/qorechain/reputation/v1/validator/{validator_address}"),
            &[],
        )
        .await
    }

    /// Returns the token burn statistics.
    pub async fn get_burn_stats(&self) -> Result<Value> {
        self.get("/qorechain/burn/v1/stats", &[]).await
    }

    /// Returns the xQORE position for an address.
    pub async fn get_xqore_position(&self, address: &str) -> Result<Value> {
        self.get(&format!("/qorechain/xqore/v1/position/{address}"), &[])
            .await
    }

    /// Returns the current inflation rate.
    pub async fn get_inflation_rate(&self) -> Result<Value> {
        self.get("/qorechain/inflation/v1/rate", &[]).await
    }
    /// Returns the raw SVM window of an address (chain v3.2.9). Answers
    /// `found: false` when none is stored;
    /// [`crate::svm_window::fetch_svm_window`] parses it.
    pub async fn get_pqc_svm_window(&self, address: &str) -> Result<Value> {
        self.get(
            &format!("/qorechain/pqc/v1/svm_window/{}", encode_segment(address)),
            &[],
        )
        .await
    }

    /// Returns the raw SVM window bound to a base58 Solana key (chain v3.2.9);
    /// [`crate::svm_window::fetch_svm_window_by_key`] parses it.
    pub async fn get_pqc_svm_window_by_key(&self, svm_pubkey_base58: &str) -> Result<Value> {
        self.get(
            &format!(
                "/qorechain/pqc/v1/svm_window_by_key/{}",
                encode_segment(svm_pubkey_base58)
            ),
            &[],
        )
        .await
    }

    /// xQORE totals: total locked and xQORE supply
    /// (`/qorechain/xqore/v1/totals`, chain v3.2.9).
    pub async fn get_xqore_totals(&self) -> Result<Value> {
        self.get("/qorechain/xqore/v1/totals", &[]).await
    }

    /// xQORE module parameters (`/qorechain/xqore/v1/params`, chain v3.2.9).
    pub async fn get_xqore_params(&self) -> Result<Value> {
        self.get("/qorechain/xqore/v1/params", &[]).await
    }

    /// A validator's QCA pool classification
    /// (`/qorechain/qca/v1/pool/{validator}`, chain v3.2.9).
    pub async fn get_qca_pool(&self, validator_address: &str) -> Result<Value> {
        self.get(
            &format!(
                "/qorechain/qca/v1/pool/{}",
                encode_segment(validator_address)
            ),
            &[],
        )
        .await
    }

    /// A suggested rollup profile for a use case
    /// (`/qorechain/rdk/v1/suggest_profile/{use_case}`, chain v3.2.9).
    pub async fn get_suggested_rollup_profile(&self, use_case: &str) -> Result<Value> {
        self.get(
            &format!(
                "/qorechain/rdk/v1/suggest_profile/{}",
                encode_segment(use_case)
            ),
            &[],
        )
        .await
    }

    /// An address's Babylon staking positions, paginated at most 100 per page
    /// (`/qorechain/babylon/v1/positions/{address}`, chain v3.2.9). Pass
    /// `pagination.next_key` of the previous page as `key` to continue.
    pub async fn get_babylon_positions(
        &self,
        address: &str,
        key: Option<&str>,
        limit: Option<u64>,
    ) -> Result<Value> {
        let limit = limit.map(|l| l.to_string()).unwrap_or_default();
        self.get(
            &format!(
                "/qorechain/babylon/v1/positions/{}",
                encode_segment(address)
            ),
            &[
                ("pagination.key", key.unwrap_or_default()),
                ("pagination.limit", &limit),
            ],
        )
        .await
    }

    /// Fair-ordering configuration (`/qorechain/fairblock/v1/config`, chain
    /// v3.2.9).
    pub async fn get_fairblock_config(&self) -> Result<Value> {
        self.get("/qorechain/fairblock/v1/config", &[]).await
    }

    // --- QCB bridge (chain v3.2.9) -------------------------------------------

    /// QCB parameters (`/qorechain/bridge/v1/qcb/params`).
    pub async fn get_qcb_params(&self) -> Result<Value> {
        self.get("/qorechain/bridge/v1/qcb/params", &[]).await
    }

    /// QCB routes and their state (`/qorechain/bridge/v1/qcb/routes`).
    pub async fn get_qcb_routes(&self) -> Result<Value> {
        self.get("/qorechain/bridge/v1/qcb/routes", &[]).await
    }

    /// The assets of one QCB route (`/qorechain/bridge/v1/qcb/assets/{route}`).
    pub async fn get_qcb_assets(&self, route: &str) -> Result<Value> {
        self.get(
            &format!("/qorechain/bridge/v1/qcb/assets/{}", encode_segment(route)),
            &[],
        )
        .await
    }

    /// One QCB deposit by id (`/qorechain/bridge/v1/qcb/deposit/{id}`).
    pub async fn get_qcb_deposit(&self, id: &str) -> Result<Value> {
        self.get(
            &format!("/qorechain/bridge/v1/qcb/deposit/{}", encode_segment(id)),
            &[],
        )
        .await
    }

    /// One QCB withdrawal by id (`/qorechain/bridge/v1/qcb/withdrawal/{id}`).
    pub async fn get_qcb_withdrawal(&self, id: &str) -> Result<Value> {
        self.get(
            &format!("/qorechain/bridge/v1/qcb/withdrawal/{}", encode_segment(id)),
            &[],
        )
        .await
    }

    /// The withdrawals of one QCB route
    /// (`/qorechain/bridge/v1/qcb/withdrawals/{route}`), paginated.
    pub async fn get_qcb_withdrawals(
        &self,
        route: &str,
        key: Option<&str>,
        limit: Option<u64>,
    ) -> Result<Value> {
        let limit = limit.map(|l| l.to_string()).unwrap_or_default();
        self.get(
            &format!(
                "/qorechain/bridge/v1/qcb/withdrawals/{}",
                encode_segment(route)
            ),
            &[
                ("pagination.key", key.unwrap_or_default()),
                ("pagination.limit", &limit),
            ],
        )
        .await
    }
}

/// Percent-encodes one URL path segment (everything but the RFC 3986
/// unreserved characters), like `encodeURIComponent` for the other SDKs.
pub(crate) fn encode_segment(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}
