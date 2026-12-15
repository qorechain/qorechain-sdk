//! Client-side chain id check.
//!
//! A client should not sign for whatever chain id a node reports. These helpers
//! read the node's chain id over REST (`/cosmos/base/tendermint/v1beta1/node_info`,
//! field `default_node_info.network`) and compare it with the chain id the
//! caller expects, returning [`Error::ChainIdMismatch`] on a difference.
//!
//! When no chain id is configured and the REST URL is one of the public preset
//! endpoints ([`crate::networks`]: mainnet `qorechain-vladi`, testnet
//! `qorechain-diana`), the node's answer must equal that preset's chain id
//! ([`accept_node_chain_id`]). Any other node's answer is adopted as before.

use serde_json::Value;

use crate::error::{Error, Result};
use crate::networks::get_network;
use crate::query::RestClient;

/// Presets whose REST endpoint is public and therefore pinned to a chain id.
const PINNED_PRESETS: [&str; 2] = ["mainnet", "testnet"];

/// Reads the chain id the node reports
/// (`GET /cosmos/base/tendermint/v1beta1/node_info`, `default_node_info.network`).
///
/// # Errors
///
/// [`Error::Http`] / [`Error::Transport`] when the node cannot be asked,
/// [`Error::InvalidResponse`] when the answer carries no chain id.
pub async fn fetch_chain_id(rest: &RestClient) -> Result<String> {
    let body = rest
        .get("/cosmos/base/tendermint/v1beta1/node_info", &[])
        .await?;
    body.get("default_node_info")
        .and_then(|n| n.get("network"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .ok_or_else(|| Error::InvalidResponse("no chain id in the node_info answer".into()))
}

/// Checks that the node behind `rest` reports `expected` as its chain id.
///
/// # Errors
///
/// [`Error::ChainIdMismatch`] when the node reports another chain id, plus the
/// errors of [`fetch_chain_id`].
pub async fn check_chain_id(rest: &RestClient, expected: &str) -> Result<()> {
    let reported = fetch_chain_id(rest).await?;
    if reported != expected {
        return Err(Error::ChainIdMismatch {
            expected: expected.to_string(),
            reported,
        });
    }
    Ok(())
}

fn normalise_url(url: &str) -> String {
    url.trim().trim_end_matches('/').to_ascii_lowercase()
}

/// The chain id of the public preset (mainnet or testnet) whose REST endpoint
/// is `rest_url`, or `None` for any other URL (local or custom nodes).
/// Surrounding whitespace, a trailing `/` and letter case are ignored.
pub fn preset_chain_id_for_rest_url(rest_url: &str) -> Option<String> {
    let wanted = normalise_url(rest_url);
    if wanted.is_empty() {
        return None;
    }
    PINNED_PRESETS.iter().find_map(|name| {
        let net = get_network(name).ok()?;
        let rest = &net.endpoints.as_ref()?.rest;
        if normalise_url(rest) == wanted {
            net.chain_id
        } else {
            None
        }
    })
}

/// Decides whether a chain id `reported` by the node at `rest_url` may be used
/// when the caller configured none. A public preset endpoint must report its
/// preset's chain id; any other node's answer is returned unchanged.
///
/// # Errors
///
/// [`Error::ChainIdMismatch`] when `rest_url` is a public preset endpoint and
/// `reported` is not that preset's chain id.
pub fn accept_node_chain_id(rest_url: &str, reported: &str) -> Result<String> {
    if let Some(expected) = preset_chain_id_for_rest_url(rest_url) {
        if reported != expected {
            return Err(Error::ChainIdMismatch {
                expected,
                reported: reported.to_string(),
            });
        }
    }
    Ok(reported.to_string())
}
