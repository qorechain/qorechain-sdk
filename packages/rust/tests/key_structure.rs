//! Key structure rule version 2: the SDK's verdicts equal the shared vectors.

use sha2::{Digest, Sha256};

use qorechain::kem::validate_kem_public_key;
use qorechain::key_integrity::{validate_registered_pqc_key, verify_proof_of_possession};
use qorechain::key_structure::{
    has_weak_key_structure, has_weak_key_structure_v1, structure_probe_signature_ml_dsa_87,
    structure_probe_verifies_ml_dsa_87, KEY_STRUCTURE_PROBE_MESSAGE, WEAK_KEY_STRUCTURE_MESSAGE,
};
use qorechain::pqc::{generate_pqc_keypair, pqc_verify};

fn fixture() -> serde_json::Value {
    let raw = std::fs::read_to_string(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/tests/fixtures/key-structure-v2-vectors.json"
    ))
    .expect("read vectors");
    serde_json::from_str(&raw).expect("parse vectors")
}

fn key(name: &str) -> Vec<u8> {
    let f = fixture();
    let v = f["vectors"]
        .as_array()
        .unwrap()
        .iter()
        .find(|v| v["Name"] == name)
        .expect("vector")
        .clone();
    hex::decode(v["PublicKey"].as_str().unwrap()).unwrap()
}

#[test]
fn every_vector_matches_the_chain() {
    let f = fixture();
    assert_eq!(
        f["probeMessage"].as_str().unwrap().as_bytes(),
        KEY_STRUCTURE_PROBE_MESSAGE
    );
    let vectors = f["vectors"].as_array().unwrap();
    assert!(vectors.len() >= 31);
    for v in vectors {
        let name = v["Name"].as_str().unwrap();
        let pk = hex::decode(v["PublicKey"].as_str().unwrap()).unwrap();
        let alg = v["AlgorithmID"].as_u64().unwrap() as u32;
        assert_eq!(
            has_weak_key_structure(alg, &pk),
            v["WeakV2"].as_bool().unwrap(),
            "{name}: v2"
        );
        assert_eq!(
            has_weak_key_structure_v1(alg, &pk),
            v["WeakV1"].as_bool().unwrap(),
            "{name}: v1"
        );
        if v["Algorithm"] == "ML-DSA-87" {
            let sig = structure_probe_signature_ml_dsa_87(&pk, KEY_STRUCTURE_PROBE_MESSAGE);
            assert_eq!(sig.len(), 4627, "{name}");
            assert_eq!(
                hex::encode(Sha256::digest(&sig)),
                v["ProbeSignatureSha256"].as_str().unwrap(),
                "{name}: probe bytes"
            );
            assert_eq!(
                structure_probe_verifies_ml_dsa_87(&pk),
                v["ProbeVerifies"].as_bool().unwrap(),
                "{name}: probe verdict"
            );
        }
    }
}

#[test]
fn all_31_vectors_for_the_standalone_probe_and_its_aliases() {
    let f = fixture();
    let vectors = f["vectors"].as_array().unwrap();
    assert_eq!(vectors.len(), 31);
    for v in vectors {
        let name = v["Name"].as_str().unwrap();
        let pk = hex::decode(v["PublicKey"].as_str().unwrap()).unwrap();
        let want = v["ProbeVerifies"].as_bool().unwrap_or(false);
        assert_eq!(structure_probe_verifies_ml_dsa_87(&pk), want, "{name}");
        assert_eq!(qorechain::key_structure_probe_verifies(&pk), want, "{name}");
        assert_eq!(
            qorechain::key_structure_probe_verifies_mldsa87(&pk),
            want,
            "{name}"
        );
        let sig = structure_probe_signature_ml_dsa_87(&pk, KEY_STRUCTURE_PROBE_MESSAGE);
        assert_eq!(
            qorechain::key_structure_probe_signature(&pk, KEY_STRUCTURE_PROBE_MESSAGE),
            sig
        );
        assert_eq!(
            qorechain::key_structure_probe_mldsa87(&pk, KEY_STRUCTURE_PROBE_MESSAGE),
            sig
        );
    }
    // The all-zero key: the probe verifies, though pqc_verify refuses the key.
    let zero = [0u8; 2592];
    assert!(structure_probe_verifies_ml_dsa_87(&zero));
    let sig = structure_probe_signature_ml_dsa_87(&zero, KEY_STRUCTURE_PROBE_MESSAGE);
    assert!(!qorechain::pqc::pqc_verify(
        &zero,
        KEY_STRUCTURE_PROBE_MESSAGE,
        &sig
    ));
}

#[test]
fn other_sizes_and_algorithms_are_not_judged() {
    assert!(!has_weak_key_structure(1, &[0u8; 100]));
    assert!(!has_weak_key_structure(9, &[0u8; 2592]));
    assert!(!structure_probe_verifies_ml_dsa_87(&[0u8; 100]));
}

#[test]
fn registration_refuses_a_weak_shape() {
    let weak = key("mldsa87 all 512");
    let err = validate_registered_pqc_key("", &weak)
        .unwrap_err()
        .to_string();
    assert!(err.contains(WEAK_KEY_STRUCTURE_MESSAGE), "{err}");
    validate_registered_pqc_key("", &generate_pqc_keypair().unwrap().public_key).unwrap();
}

#[test]
fn verifiers_refuse_a_key_the_probe_verifies_for() {
    let weak = key("mldsa87 all 512");
    let msg = b"any message";
    assert!(!pqc_verify(
        &weak,
        msg,
        &structure_probe_signature_ml_dsa_87(&weak, msg)
    ));
    let proof = structure_probe_signature_ml_dsa_87(&weak, KEY_STRUCTURE_PROBE_MESSAGE);
    assert!(!verify_proof_of_possession("c", "qor1x", &weak, &proof));
}

#[test]
fn kem_registration_refuses_a_weak_shape() {
    let err = validate_kem_public_key(2, &key("mlkem1024 monomials X^5 X^77 X^130 X^200"))
        .unwrap_err()
        .to_string();
    assert!(err.contains(WEAK_KEY_STRUCTURE_MESSAGE), "{err}");
    validate_kem_public_key(2, &key("mlkem1024 honest 0")).unwrap();
}
