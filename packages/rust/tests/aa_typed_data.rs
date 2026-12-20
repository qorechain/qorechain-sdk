//! EIP-712 form of the readable linked-key authorization (chain v3.3.0),
//! checked against the chain's golden vectors.

use qorechain::authenticator::eip191_digest;
use qorechain::authorization::{
    authorization_details_text, authorization_text, authorization_typed_data,
    authorization_typed_data_hash, cosmos_authorization_text, cosmos_authorization_typed_data_hash,
    evm_authorization_text, evm_authorization_typed_data_hash, sign_authorization_typed_data,
    AUTHORIZATION_TYPED_DOMAIN_NAME, AUTHORIZATION_TYPED_DOMAIN_VERSION,
    AUTHORIZATION_TYPED_PRIMARY_TYPE,
};
use serde_json::Value;

fn vectors() -> Vec<Value> {
    serde_json::from_str(include_str!("fixtures/aa-readable-auth-vectors.json")).unwrap()
}

fn digest(v: &Value) -> [u8; 32] {
    hex::decode(v["digest"].as_str().unwrap().trim_start_matches("0x"))
        .unwrap()
        .try_into()
        .unwrap()
}

fn h(s: &Value) -> String {
    s.as_str().unwrap().trim_start_matches("0x").to_string()
}

#[test]
fn every_vector_matches_text_personal_sign_and_typed_hash() {
    for v in vectors() {
        let name = v["name"].as_str().unwrap();
        let (action, chain, account, details) = (
            v["action"].as_str().unwrap(),
            v["chain"].as_str().unwrap(),
            v["account"].as_str().unwrap(),
            v["details"].as_str().unwrap(),
        );
        let d = digest(&v);
        let text = authorization_text(action, chain, account, details, &d);
        assert_eq!(text, v["text"].as_str().unwrap(), "{name}");
        assert_eq!(hex::encode(text.as_bytes()), h(&v["text_hex"]), "{name}");
        assert_eq!(
            hex::encode(eip191_digest(text.as_bytes())),
            h(&v["personal_sign_hash"]),
            "{name}"
        );
        assert_eq!(
            hex::encode(authorization_typed_data_hash(
                action, chain, account, details, &d
            )),
            h(&v["typed_data_hash"]),
            "{name}"
        );
    }
}

#[test]
fn lane_helpers_match_the_vectors() {
    for v in vectors() {
        let (chain, account, d) = (
            v["chain"].as_str().unwrap(),
            v["account"].as_str().unwrap(),
            digest(&v),
        );
        let want = h(&v["typed_data_hash"]);
        match v["name"].as_str().unwrap() {
            "cosmos send" => {
                let got = cosmos_authorization_typed_data_hash(
                    chain,
                    account,
                    "qor1recipient",
                    "1500000uqor",
                    4,
                    &d,
                );
                assert_eq!(hex::encode(got), want);
                assert_eq!(
                    cosmos_authorization_text(
                        chain,
                        account,
                        "qor1recipient",
                        "1500000uqor",
                        4,
                        &d
                    ),
                    v["text"].as_str().unwrap()
                );
            }
            "evm call" => {
                let data = hex::decode("a9059cbb0102").unwrap();
                let to = "0x00000000000000000000000000000000000000aa";
                let got = evm_authorization_typed_data_hash(
                    chain,
                    account,
                    to,
                    "1500000000000000000",
                    &data,
                    50_000,
                    2,
                    &d,
                )
                .unwrap();
                assert_eq!(hex::encode(got), want);
                assert_eq!(
                    evm_authorization_text(
                        chain,
                        account,
                        to,
                        "1500000000000000000",
                        &data,
                        50_000,
                        2,
                        &d
                    )
                    .unwrap(),
                    v["text"].as_str().unwrap()
                );
            }
            "evm deploy" => {
                let got = evm_authorization_typed_data_hash(
                    chain,
                    account,
                    "",
                    "0",
                    &[0x60, 0x80],
                    3_000_000,
                    1,
                    &d,
                )
                .unwrap();
                assert_eq!(hex::encode(got), want);
            }
            _ => {}
        }
    }
}

#[test]
fn details_text_joins_lines_without_trailing_newline() {
    assert_eq!(
        authorization_details_text(&[("to", "a".into()), ("nonce", "1".into())]),
        "to: a\nnonce: 1"
    );
    assert_eq!(authorization_details_text(&[]), "");
}

#[test]
fn typed_data_json_is_what_eth_sign_typed_data_v4_takes() {
    let v = &vectors()[0];
    let d = digest(v);
    let j = authorization_typed_data(
        "send",
        "qorechain-diana",
        "qor1account",
        v["details"].as_str().unwrap(),
        &d,
    );
    assert_eq!(j["primaryType"], AUTHORIZATION_TYPED_PRIMARY_TYPE);
    assert_eq!(j["domain"]["name"], AUTHORIZATION_TYPED_DOMAIN_NAME);
    assert_eq!(j["domain"]["version"], AUTHORIZATION_TYPED_DOMAIN_VERSION);
    assert!(j["domain"].get("chainId").is_none());
    assert_eq!(
        j["types"]["EIP712Domain"],
        serde_json::json!([{"name":"name","type":"string"},{"name":"version","type":"string"}])
    );
    assert_eq!(
        j["types"]["QoreChainAuthorization"],
        serde_json::json!([
            {"name":"action","type":"string"},{"name":"chain","type":"string"},
            {"name":"account","type":"string"},{"name":"details","type":"string"},
            {"name":"digest","type":"bytes32"}
        ])
    );
    assert_eq!(j["message"]["digest"], v["digest"]);
    assert_eq!(j["message"]["details"], v["details"]);
}

#[test]
fn signature_recovers_to_the_signing_address() {
    use k256::ecdsa::{RecoveryId, Signature, VerifyingKey};
    let key = [7u8; 32];
    let v = &vectors()[0];
    let hash = authorization_typed_data_hash(
        "send",
        "qorechain-diana",
        "qor1account",
        v["details"].as_str().unwrap(),
        &digest(v),
    );
    let sig = sign_authorization_typed_data(&key, &hash).unwrap();
    assert_eq!(sig.len(), 65);
    assert!(sig[64] == 27 || sig[64] == 28);
    let rec = VerifyingKey::recover_from_prehash(
        &hash,
        &Signature::from_slice(&sig[..64]).unwrap(),
        RecoveryId::from_byte(sig[64] - 27).unwrap(),
    )
    .unwrap();
    let signer = k256::ecdsa::SigningKey::from_slice(&key).unwrap();
    assert_eq!(&rec, signer.verifying_key());
}
