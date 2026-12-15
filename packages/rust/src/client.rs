//! The top-level [`create_client`] factory and [`ClientBuilder`] for the
//! QoreChain Rust SDK.
//!
//! [`create_client`] resolves a [`NetworkConfig`](crate::networks::NetworkConfig)
//! (applying any endpoint overrides) and composes the read clients
//! ([`RestClient`] and the `qor_*` [`QorClient`]) plus a static fee
//! convenience.
//!
//! Network resolution rules:
//! - The default network is `"testnet"`. `"testnet"` and `"mainnet"` default
//!   to the public endpoints, `"localnet"` to a node on localhost (see
//!   [`mod@crate::networks`]); any endpoint can be overridden.

use crate::error::{Error, Result};
use crate::networks::{get_network, Endpoints, NetworkConfig};
use crate::query::{QorClient, RestClient};
use serde_json::{json, Value};

/// Optional per-endpoint URL overrides. `None` fields keep their preset defaults.
#[derive(Debug, Clone, Default)]
pub struct EndpointOverrides {
    /// Native REST (LCD) endpoint.
    pub rest: Option<String>,
    /// Native gRPC endpoint.
    pub grpc: Option<String>,
    /// Consensus RPC endpoint.
    pub rpc: Option<String>,
    /// EVM JSON-RPC endpoint.
    pub evm_rpc: Option<String>,
    /// EVM WebSocket endpoint.
    pub evm_ws: Option<String>,
    /// SVM JSON-RPC endpoint.
    pub svm_rpc: Option<String>,
}

/// Builder for a composed [`Client`].
#[derive(Debug, Clone)]
pub struct ClientBuilder {
    network: String,
    overrides: EndpointOverrides,
    chain_id: Option<String>,
    http: Option<reqwest::Client>,
}

impl Default for ClientBuilder {
    fn default() -> Self {
        Self {
            network: "testnet".into(),
            overrides: EndpointOverrides::default(),
            chain_id: None,
            http: None,
        }
    }
}

impl ClientBuilder {
    /// Starts a new builder defaulting to the `testnet` network.
    pub fn new() -> Self {
        Self::default()
    }

    /// Selects the network preset (default `"testnet"`).
    pub fn network(mut self, network: impl Into<String>) -> Self {
        self.network = network.into();
        self
    }

    /// Overrides the REST (LCD) endpoint.
    pub fn rest(mut self, url: impl Into<String>) -> Self {
        self.overrides.rest = Some(url.into());
        self
    }

    /// Overrides the gRPC endpoint.
    pub fn grpc(mut self, url: impl Into<String>) -> Self {
        self.overrides.grpc = Some(url.into());
        self
    }

    /// Overrides the consensus RPC endpoint.
    pub fn rpc(mut self, url: impl Into<String>) -> Self {
        self.overrides.rpc = Some(url.into());
        self
    }

    /// Overrides the EVM JSON-RPC endpoint.
    pub fn evm_rpc(mut self, url: impl Into<String>) -> Self {
        self.overrides.evm_rpc = Some(url.into());
        self
    }

    /// Overrides the EVM WebSocket endpoint.
    pub fn evm_ws(mut self, url: impl Into<String>) -> Self {
        self.overrides.evm_ws = Some(url.into());
        self
    }

    /// Overrides the SVM JSON-RPC endpoint.
    pub fn svm_rpc(mut self, url: impl Into<String>) -> Self {
        self.overrides.svm_rpc = Some(url.into());
        self
    }

    /// Overrides the resolved chain ID (meaningful only for mainnet).
    pub fn chain_id(mut self, chain_id: impl Into<String>) -> Self {
        self.chain_id = Some(chain_id.into());
        self
    }

    /// Supplies the `reqwest::Client` used for all requests. Optional; without
    /// it the SDK uses a client with a 30 s request timeout.
    pub fn http_client(mut self, http: reqwest::Client) -> Self {
        self.http = Some(http);
        self
    }

    /// Builds the composed [`Client`].
    ///
    /// Returns an error if the network is unknown or a required endpoint
    /// (`rest`, `evm_rpc`) is missing.
    pub fn build(self) -> Result<Client> {
        let resolved = resolve_network(&self.network, &self.overrides, self.chain_id.as_deref())?;
        let eps = resolved
            .endpoints
            .as_ref()
            .ok_or_else(|| Error::MissingEndpoint("rest".to_string()))?;

        let rest_url = require_endpoint("rest", &eps.rest)?;
        let evm_url = require_endpoint("evm_rpc", &eps.evm_rpc)?;

        let http = self.http.unwrap_or_else(crate::query::default_http_client);
        let rest = RestClient::with_client(rest_url, http.clone());
        let qor = QorClient::from_jsonrpc(crate::query::JsonRpcClient::with_client(evm_url, http));
        let fees = Fees { _private: () };

        Ok(Client {
            network: resolved,
            rest,
            qor,
            fees,
        })
    }
}

/// A composed QoreChain client: resolved config, read clients, fee helper.
#[derive(Debug, Clone)]
pub struct Client {
    /// The resolved network configuration.
    pub network: NetworkConfig,
    /// REST (LCD) read client.
    pub rest: RestClient,
    /// `qor_*` JSON-RPC read client.
    pub qor: QorClient,
    /// Static fee convenience (sends no request).
    pub fees: Fees,
}

impl Client {
    /// Checks that the node at the resolved REST endpoint reports the resolved
    /// chain id (the preset's, or the [`ClientBuilder::chain_id`] override).
    /// Call it before signing to make sure the node serves the chain you expect.
    ///
    /// # Errors
    ///
    /// [`Error::ChainIdMismatch`] when the node reports another chain id;
    /// [`Error::InvalidInput`] when no chain id is resolved; plus the errors
    /// of [`crate::chain_id::fetch_chain_id`].
    pub async fn check_chain_id(&self) -> Result<()> {
        let expected = self
            .network
            .chain_id
            .as_deref()
            .filter(|c| !c.is_empty())
            .ok_or_else(|| {
                Error::InvalidInput(format!(
                    "no chain id is configured for the {} preset; set ClientBuilder::chain_id",
                    self.network.name
                ))
            })?;
        crate::chain_id::check_chain_id(&self.rest, expected).await
    }
}

/// The fee-sizing convenience surface: a deterministic static fee.
///
/// It sends no request. The node fee advice route
/// ([`RestClient::get_fee_estimate`]) is node-local, so it is not used to size
/// fees; for an exact gas limit simulate with [`crate::tx::estimate_fee`].
#[derive(Debug, Clone)]
pub struct Fees {
    _private: (),
}

// Static fee parameters.
// Above the 0.1uqor/gas genesis min-gas-price (BaseFee) enforced on both networks.
const STATIC_FALLBACK_GAS_PRICE: &str = "0.15";
const STATIC_FALLBACK_DENOM: &str = "uqor";
const STATIC_FALLBACK_GAS: &str = "200000";

impl Fees {
    /// Returns the deterministic static fee: 200,000 gas at 0.15 uqor per gas.
    /// It sends no request (it used to ask the fee advice route first and fall
    /// back to this same fee; that route is node-local advice, so it is no
    /// longer asked). `urgency` is accepted for compatibility and does not change
    /// the result.
    ///
    /// The gas is a fixed 200,000: do not use it for a transaction that carries
    /// a CosmWasm execute / instantiate / migrate or a `MsgCrossVMCall` (their
    /// gas varies; use auto / simulation, see
    /// [`crate::tx::refuse_fixed_gas_for`]). The returned
    /// value is a Native `StdFee`-shaped JSON document
    /// (`{"amount":[...],"gas":...}`).
    pub async fn estimate(&self, urgency: &str) -> Result<Value> {
        let _ = urgency;
        static_fee(
            STATIC_FALLBACK_GAS,
            STATIC_FALLBACK_GAS_PRICE,
            STATIC_FALLBACK_DENOM,
            "",
        )
    }
}

impl Fees {
    /// As [`Fees::estimate`], for a transaction carrying messages of
    /// `type_urls`: refuses the fixed 200,000 gas when one of them is a
    /// CosmWasm execute / instantiate / migrate or a `MsgCrossVMCall`.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidInput`] asking for simulation ("auto") or an explicit
    /// gas limit; otherwise as [`Fees::estimate`].
    pub async fn estimate_for<'a>(
        &self,
        urgency: &str,
        type_urls: impl IntoIterator<Item = &'a str>,
    ) -> Result<Value> {
        crate::tx::refuse_fixed_gas_for(type_urls)?;
        self.estimate(urgency).await
    }
}

/// Builds a `StdFee` JSON doc. When `amount` is non-empty it is used directly;
/// otherwise the fee is computed as `ceil(gas * gas_price)`.
fn static_fee(gas: &str, gas_price: &str, denom: &str, amount: &str) -> Result<Value> {
    let amount = if amount.is_empty() {
        compute_ceil_fee(gas, gas_price)?
    } else {
        amount.to_string()
    };
    Ok(json!({
        "amount": [{ "denom": denom, "amount": amount }],
        "gas": gas,
    }))
}

/// Returns `ceil(gas * gas_price)` using integer (`u128`) math to avoid
/// floating-point drift. `gas_price` is a non-negative decimal string.
fn compute_ceil_fee(gas: &str, gas_price: &str) -> Result<String> {
    let gas_units: u128 = gas
        .parse()
        .map_err(|_| Error::Denom(format!("invalid gas: {gas}")))?;
    let (int_part, frac_part) = match gas_price.split_once('.') {
        Some((i, f)) => (i, f),
        None => (gas_price, ""),
    };
    let ip: u128 = or_zero(int_part)
        .parse()
        .map_err(|_| Error::Denom(format!("invalid gas price: {gas_price}")))?;
    let fp: u128 = or_zero(frac_part)
        .parse()
        .map_err(|_| Error::Denom(format!("invalid gas price: {gas_price}")))?;
    let scale = 10u128.pow(frac_part.len() as u32);
    let numerator = ip * scale + fp;
    let raw = gas_units * numerator;
    // ceil division.
    Ok(raw.div_ceil(scale).to_string())
}

fn or_zero(s: &str) -> &str {
    if s.is_empty() {
        "0"
    } else {
        s
    }
}

fn resolve_network(
    network: &str,
    overrides: &EndpointOverrides,
    chain_id: Option<&str>,
) -> Result<NetworkConfig> {
    // Live preset (testnet or mainnet): start from it, then overlay endpoint
    // overrides onto the defaults.
    let mut resolved = get_network(network)?;
    if let Some(eps) = resolved.endpoints.as_mut() {
        overlay(eps, overrides);
    }
    if let Some(cid) = chain_id {
        resolved.chain_id = Some(cid.to_string());
    }
    Ok(resolved)
}

fn overlay(eps: &mut Endpoints, o: &EndpointOverrides) {
    if let Some(v) = &o.rest {
        eps.rest = v.clone();
    }
    if let Some(v) = &o.grpc {
        eps.grpc = Some(v.clone());
    }
    if let Some(v) = &o.rpc {
        eps.rpc = v.clone();
    }
    if let Some(v) = &o.evm_rpc {
        eps.evm_rpc = v.clone();
    }
    if let Some(v) = &o.evm_ws {
        eps.evm_ws = Some(v.clone());
    }
    if let Some(v) = &o.svm_rpc {
        eps.svm_rpc = Some(v.clone());
    }
}

fn require_endpoint(key: &str, value: &str) -> Result<String> {
    if value.is_empty() {
        return Err(Error::MissingEndpoint(key.to_string()));
    }
    Ok(value.to_string())
}

/// Creates a composed [`Client`] for the given network preset (`"mainnet"`,
/// `"testnet"` or `"localnet"`) with its default endpoints.
///
/// This is a convenience wrapper over [`ClientBuilder`]. It returns an error if
/// the network is unknown or a required endpoint is missing.
pub fn create_client(network: &str) -> Result<Client> {
    ClientBuilder::new().network(network).build()
}
