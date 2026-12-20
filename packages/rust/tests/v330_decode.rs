//! Refusals that arrive as text (a failed simulation, a query error) and the
//! "already proven" refusal of a possession proof decode to typed errors.

use qorechain::tx::errors::{
    PQC_POSSESSION_ALREADY_PROVEN_KIND, PQC_POSSESSION_ALREADY_PROVEN_REASON,
};
use qorechain::tx::{check_broadcast_response, decode_refusal_text, decode_tx_error};

const ALREADY: &str =
    "PQC proof of possession does not verify: the key of qor1abc is already proven";

#[test]
fn already_proven_has_its_own_kind() {
    let e = decode_tx_error(231, "pqc", ALREADY).unwrap();
    assert_eq!(e.reason, PQC_POSSESSION_ALREADY_PROVEN_REASON);
    assert_eq!(
        e.reason,
        "this key's possession is already proven; nothing to send"
    );
    assert_eq!(e.kind(), Some(PQC_POSSESSION_ALREADY_PROVEN_KIND));
    assert_eq!(
        PQC_POSSESSION_ALREADY_PROVEN_KIND,
        "pqc_possession_already_proven"
    );
    // A plain 231 keeps the generic hint.
    let e = decode_tx_error(231, "pqc", "PQC proof of possession does not verify").unwrap();
    assert_ne!(e.kind(), Some(PQC_POSSESSION_ALREADY_PROVEN_KIND));
    // From text only (a failed simulation).
    let e = decode_refusal_text(&format!(
        "rpc error: code = Unknown desc = {ALREADY}: invalid request"
    ))
    .unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 231));
    assert_eq!(e.kind(), Some(PQC_POSSESSION_ALREADY_PROVEN_KIND));
    // A bridge deposit "already proven" is not this refusal.
    let e = decode_tx_error(12, "bridge", "deposit d1 is already proven").unwrap();
    assert_ne!(e.kind(), Some(PQC_POSSESSION_ALREADY_PROVEN_KIND));
}

#[test]
fn codespace_and_code_are_read_from_the_text() {
    let e = decode_refusal_text(
        "failed to execute message; message index: 0: proof rejected: codespace: pqc code: 231",
    )
    .unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 231));
    assert!(e.reason.contains("proof of possession"), "{}", e.reason);

    let e = decode_refusal_text("tx refused; code: 12, codespace: stakingtier").unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("stakingtier", 12));

    // "Query failed with (N)": the text table first, then sdk N.
    let e = decode_refusal_text(
        "Query failed with (6): rpc error: code = Unknown desc = PQC account already registered",
    )
    .unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 7));
    let e = decode_refusal_text("Query failed with (6): rpc error: code = Unknown desc = boom")
        .unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("sdk", 6));

    assert!(
        decode_refusal_text("rpc error: code = Unavailable desc = connection refused").is_none()
    );
}

#[test]
fn a_check_tx_refusal_in_a_broadcast_answer_is_typed() {
    let ok = serde_json::json!({"tx_response": {"txhash": "A", "code": 0}});
    assert!(check_broadcast_response(&ok).is_ok());
    let refused = serde_json::json!({"tx_response": {
        "txhash": "B", "code": 231, "codespace": "pqc", "raw_log": ALREADY,
    }});
    let err = check_broadcast_response(&refused).unwrap_err();
    assert_eq!(err.kind(), Some(PQC_POSSESSION_ALREADY_PROVEN_KIND));
    assert_eq!(err.tx_hash(), Some("B"));
    match err {
        qorechain::Error::Tx(e) => assert_eq!((e.codespace.as_str(), e.code), ("pqc", 231)),
        other => panic!("{other:?}"),
    }
}

#[test]
fn invalid_pqc_key_length_wins_over_query_failed() {
    let text = "Query failed with (6): rpc error: code = Unknown desc = dilithium pubkey required for hybrid or pqc_only key type: invalid PQC key length [cosmos/cosmos-sdk@v0.53/baseapp/baseapp.go:1000] with gas used: '1159': unknown request";
    let e = decode_refusal_text(text).unwrap();
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 3));
    assert_eq!(
        e.kind(),
        Some(qorechain::tx::errors::PQC_KEY_INVALID_LENGTH_KIND)
    );
    assert_eq!(
        qorechain::tx::errors::PQC_KEY_INVALID_LENGTH_KIND,
        "pqc_key_invalid_length"
    );
    assert_eq!(
        decode_tx_error(3, "pqc", "").unwrap().kind(),
        Some("pqc_key_invalid_length")
    );
}
