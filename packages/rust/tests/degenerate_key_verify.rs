//! Verifiers and the migration builder refuse a degenerate ML-DSA-87 key.

use sha3::digest::{ExtendableOutput, Update, XofReader};
use sha3::Shake256;

use qorechain::accounts::derive_native_account;
use qorechain::key_integrity::{
    is_degenerate_pqc_public_key, proof_of_possession_sign_bytes, verify_proof_of_possession,
};
use qorechain::pqc::{generate_pqc_keypair, pqc_sign, pqc_verify, ALGORITHM_DILITHIUM5};
use qorechain::pqc_dx::{MigrateKeyOptions, PqcDx};
use qorechain::signbytes::SignBytesMode;
use qorechain::tx::{BroadcastMode, Coin, Fee};

fn shake64(parts: &[&[u8]]) -> Vec<u8> {
    let mut h = Shake256::default();
    for p in parts {
        h.update(p);
    }
    let mut out = vec![0u8; 64];
    h.finalize_xof().read(&mut out);
    out
}

/// A signature that satisfies the ML-DSA-87 equations for the all-zero key
/// without a secret: with t1 = 0 and z = 0, w'1 = 0.
fn forge_for_zero_key(message: &[u8]) -> (Vec<u8>, Vec<u8>) {
    let pk = vec![0u8; 2592];
    let tr = shake64(&[&pk]);
    let mu = shake64(&[&tr, &[0, 0], message]);
    let mut sig = shake64(&[&mu, &[0u8; 1024]]);
    for _ in 0..896 {
        sig.extend_from_slice(&[0, 0, 8, 0, 0x80]);
    }
    sig.extend_from_slice(&[0u8; 83]);
    (pk, sig)
}

#[test]
fn pqc_verify_refuses_degenerate_key() {
    let msg = b"degenerate key forgery";
    let (pk, sig) = forge_for_zero_key(msg);
    assert_eq!(sig.len(), 4627);
    assert!(is_degenerate_pqc_public_key(&pk));
    assert!(!pqc_verify(&pk, msg, &sig), "forged signature accepted");
    let kp = generate_pqc_keypair().unwrap();
    let good = pqc_sign(&kp.secret_key, msg).unwrap();
    assert!(pqc_verify(&kp.public_key, msg, &good));
}

#[test]
fn verify_proof_of_possession_refuses_degenerate_key() {
    let pk = vec![0u8; 2592];
    let bz =
        proof_of_possession_sign_bytes("qorechain-diana", ALGORITHM_DILITHIUM5, "qor1test", &pk)
            .unwrap();
    let (_, proof) = forge_for_zero_key(&bz);
    assert!(!verify_proof_of_possession(
        "qorechain-diana",
        "qor1test",
        &pk,
        &proof
    ));
}

#[test]
fn build_migrate_refuses_degenerate_new_key() {
    let acc = derive_native_account(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        0,
    )
    .unwrap();
    let dx = PqcDx {
        sender: acc.address.clone(),
        private_key: acc.private_key.clone(),
        public_key: acc.public_key.clone(),
        pqc_public_key: vec![7u8; 2592],
        pqc_secret_key: vec![9u8; 4896],
        chain_id: "qorechain-diana".into(),
        account_number: 1,
        sequence: 0,
        fee: Fee {
            amount: vec![Coin {
                denom: "uqor".into(),
                amount: "5000".into(),
            }],
            gas: "200000".into(),
            granter: String::new(),
            payer: String::new(),
        },
        key_type: String::new(),
        rest_url: "http://127.0.0.1:1".into(),
        mode: BroadcastMode::Sync,
        qor: None,
        sign_bytes: SignBytesMode::Auto,
    };
    let mut degenerate = vec![0u8; 2592];
    degenerate[..32].fill(7);
    let err = dx
        .build_migrate_pqc_key(&MigrateKeyOptions {
            old_public_key: vec![1u8; 2592],
            new_public_key: degenerate,
            new_algorithm_id: 0,
            old_signature: vec![0xaa],
            new_signature: vec![0xbb],
        })
        .expect_err("degenerate new key refused");
    assert!(err.to_string().contains("t1"), "{err}");
}
