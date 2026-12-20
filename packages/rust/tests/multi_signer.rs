//! Several hybrid signers in one transaction. From chain v3.3.0 a transaction
//! carries at most one post-quantum signature: two or more distinct keys are
//! refused before signing.

use cosmrs::proto::cosmos::bank::v1beta1::MsgSend;
use cosmrs::proto::cosmos::base::v1beta1::Coin as ProtoCoin;
use cosmrs::proto::cosmos::tx::v1beta1::{AuthInfo, SignDoc, TxBody, TxRaw};
use cosmrs::proto::traits::Message;
use k256::ecdsa::signature::Verifier;

use qorechain::accounts::{derive_native_account, Secp256k1Account};
use qorechain::error::KIND_PQC_SINGLE_HYBRID_EXTENSION;
use qorechain::pqc::{generate_pqc_keypair, pqc_sign, pqc_verify, PqcKeypair, HYBRID_SIG_TYPE_URL};
use qorechain::proto::qorechain::pqc::v1::PqcHybridSignature;
use qorechain::signbytes::{hybrid_sign_bytes, SignBytesVersion};
use qorechain::tx::errors::PQC_SINGLE_HYBRID_EXTENSION_REASON;
use qorechain::tx::{
    attach_multi_signer_hybrid_signatures, build_hybrid_tx, build_multi_signer_auth_info,
    build_multi_signer_hybrid_tx, multi_signer_hybrid_sign_bytes, sign_direct_signature,
    BuildHybridTxParams, BuildMultiSignerHybridTxParams, Coin, Fee, HybridSigner,
    Message as TxMessage, MultiSignerBuiltTx, MultiSignerHybridSignRequest,
};

/// Public test mnemonic only (BIP-39 test vector); never a real secret.
const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const CHAIN_ID: &str = "qorechain-diana";

fn fee() -> Fee {
    Fee {
        amount: vec![Coin {
            denom: "uqor".into(),
            amount: "5000".into(),
        }],
        gas: "400000".into(),
        granter: String::new(),
        payer: String::new(),
    }
}

fn accounts() -> Vec<Secp256k1Account> {
    (0..3)
        .map(|i| derive_native_account(TEST_MNEMONIC, i).unwrap())
        .collect()
}

fn keys() -> Vec<PqcKeypair> {
    (0..3).map(|_| generate_pqc_keypair().unwrap()).collect()
}

fn msg(a: &Secp256k1Account) -> TxMessage {
    TxMessage {
        type_url: "/cosmos.bank.v1beta1.MsgSend".into(),
        value: MsgSend {
            from_address: a.address.clone(),
            to_address: a.address.clone(),
            amount: vec![ProtoCoin {
                denom: "uqor".into(),
                amount: "1".into(),
            }],
        }
        .encode_to_vec(),
    }
}

fn build(
    accs: &[Secp256k1Account],
    kps: &[Option<PqcKeypair>],
    allow_keyless: bool,
) -> qorechain::Result<MultiSignerBuiltTx> {
    build_multi_signer_hybrid_tx(BuildMultiSignerHybridTxParams {
        signers: accs
            .iter()
            .zip(kps)
            .enumerate()
            .map(|(i, (a, k))| HybridSigner {
                private_key: a.private_key.clone(),
                public_key: a.public_key.clone(),
                account_number: 10 + i as u64,
                sequence: i as u64,
                pqc_keypair: k.clone(),
            })
            .collect(),
        messages: accs.iter().map(msg).collect(),
        fee: fee(),
        chain_id: CHAIN_ID.into(),
        memo: String::new(),
        timeout_height: 0,
        sign_bytes_version: Some(SignBytesVersion::V2),
        allow_keyless_signers: allow_keyless,
    })
}

fn extensions(body: &[u8]) -> Vec<PqcHybridSignature> {
    TxBody::decode(body)
        .unwrap()
        .extension_options
        .iter()
        .map(|o| {
            assert_eq!(o.type_url, HYBRID_SIG_TYPE_URL);
            PqcHybridSignature::decode(o.value.as_slice()).unwrap()
        })
        .collect()
}

fn b0(body: &[u8]) -> Vec<u8> {
    let mut b = TxBody::decode(body).unwrap();
    b.extension_options.clear();
    b.encode_to_vec()
}

fn request(
    accs: &[Secp256k1Account],
    pubkeys: &[Option<Vec<u8>>],
) -> qorechain::Result<MultiSignerHybridSignRequest> {
    let body = TxBody {
        messages: accs
            .iter()
            .map(|a| {
                let m = msg(a);
                cosmrs::Any {
                    type_url: m.type_url,
                    value: m.value,
                }
            })
            .collect(),
        ..Default::default()
    }
    .encode_to_vec();
    let auth = build_multi_signer_auth_info(
        &accs
            .iter()
            .enumerate()
            .map(|(i, a)| (a.public_key.clone(), i as u64))
            .collect::<Vec<_>>(),
        &fee(),
    )?;
    multi_signer_hybrid_sign_bytes(
        &body,
        &auth,
        CHAIN_ID,
        pubkeys,
        Some(SignBytesVersion::V2),
        false,
    )
}

fn assert_single_extension_refusal(err: qorechain::Error) {
    assert_eq!(err.kind(), Some(KIND_PQC_SINGLE_HYBRID_EXTENSION), "{err}");
    assert_eq!(
        err.to_string(),
        "a transaction carries at most one post-quantum signature; send one transaction per \
         post-quantum signer or use a post-quantum multisig account"
    );
    assert_eq!(err.to_string(), PQC_SINGLE_HYBRID_EXTENSION_REASON);
}

#[test]
fn two_signers_two_keys_refused() {
    let (accs, ks) = (accounts(), keys());
    let err = build(
        &accs[..2],
        &[Some(ks[0].clone()), Some(ks[1].clone())],
        false,
    )
    .unwrap_err();
    assert_single_extension_refusal(err);
    // Shared keys do not help when a second distinct key is present.
    let err = build(
        &accs,
        &[
            Some(ks[1].clone()),
            Some(ks[0].clone()),
            Some(ks[1].clone()),
        ],
        false,
    )
    .unwrap_err();
    assert_single_extension_refusal(err);
}

#[test]
fn shared_key_takes_one_extension() {
    let (accs, ks) = (accounts(), keys());
    let built = build(
        &accs,
        &[
            Some(ks[1].clone()),
            Some(ks[1].clone()),
            Some(ks[1].clone()),
        ],
        false,
    )
    .unwrap();
    let exts = extensions(&built.body_bytes);
    assert_eq!(exts.len(), 1);
    assert_eq!(built.pqc_public_keys, vec![ks[1].public_key.clone()]);
    let expected = hybrid_sign_bytes(
        SignBytesVersion::V2,
        CHAIN_ID,
        &b0(&built.body_bytes),
        &built.auth_info_bytes,
    );
    assert_eq!(built.pqc_signed_message, expected);
    assert!(pqc_verify(
        &ks[1].public_key,
        &expected,
        &exts[0].pqc_signature
    ));
    let auth = AuthInfo::decode(built.auth_info_bytes.as_slice()).unwrap();
    assert_eq!(
        auth.signer_infos
            .iter()
            .map(|s| s.sequence)
            .collect::<Vec<_>>(),
        vec![0, 1, 2]
    );
    let raw = TxRaw::decode(built.tx_raw_bytes.as_slice()).unwrap();
    assert_eq!(raw.signatures.len(), 3);
    for (i, a) in accs.iter().enumerate() {
        let doc = SignDoc {
            body_bytes: built.body_bytes.clone(),
            auth_info_bytes: built.auth_info_bytes.clone(),
            chain_id: CHAIN_ID.into(),
            account_number: 10 + i as u64,
        };
        let sig = k256::ecdsa::Signature::from_slice(&raw.signatures[i]).unwrap();
        k256::ecdsa::VerifyingKey::from_sec1_bytes(&a.public_key)
            .unwrap()
            .verify(&doc.encode_to_vec(), &sig)
            .expect("classical signature must verify");
    }
}

#[test]
fn single_key_is_todays_single_signer_tx() {
    let (accs, ks) = (accounts(), keys());
    let built = build(&accs[..1], &[Some(ks[0].clone())], false).unwrap();
    let single = build_hybrid_tx(BuildHybridTxParams {
        private_key: accs[0].private_key.clone(),
        public_key: accs[0].public_key.clone(),
        pqc_secret_key: ks[0].secret_key.clone(),
        pqc_public_key: ks[0].public_key.clone(),
        messages: vec![msg(&accs[0])],
        fee: fee(),
        chain_id: CHAIN_ID.into(),
        account_number: 10,
        sequence: 0,
        memo: String::new(),
        timeout_height: 0,
        include_pqc_public_key: false,
        sign_bytes_version: Some(SignBytesVersion::V2),
    })
    .unwrap();
    assert_eq!(built.tx_raw_bytes, single.tx_raw_bytes);
}

#[test]
fn keyless_signer_refused_unless_allowed() {
    let (accs, ks) = (accounts(), keys());
    let err = build(&accs[..2], &[Some(ks[0].clone()), None], false).unwrap_err();
    assert!(err.to_string().contains("no post-quantum key"), "{err}");
    let built = build(&accs[..2], &[Some(ks[0].clone()), None], true).unwrap();
    assert_eq!(extensions(&built.body_bytes).len(), 1);
    let err = build(&accs[..2], &[None, None], true).unwrap_err();
    assert!(err.to_string().contains("no signer holds"), "{err}");
}

#[test]
fn keypair_mismatch_refused() {
    let (accs, ks) = (accounts(), keys());
    let bad = PqcKeypair {
        public_key: ks[0].public_key.clone(),
        secret_key: ks[1].secret_key.clone(),
    };
    let err = build(&accs[..1], &[Some(bad)], false).unwrap_err();
    assert!(err.to_string().contains("does not verify"), "{err}");
}

#[test]
fn duplicate_classical_signer_refused() {
    let accs = accounts();
    let pk = accs[0].public_key.clone();
    assert!(build_multi_signer_auth_info(&[(pk.clone(), 0), (pk, 0)], &fee()).is_err());
}

#[test]
fn distributed_flow_matches_one_shot() {
    let (accs, ks) = (accounts(), keys());
    let pubs = [
        Some(ks[0].public_key.clone()),
        Some(ks[0].public_key.clone()),
        Some(ks[0].public_key.clone()),
    ];
    let req = request(&accs, &pubs).unwrap();
    assert_eq!(req.signer_key_index, vec![Some(0), Some(0), Some(0)]);
    let sigs = vec![pqc_sign(&ks[0].secret_key, &req.sign_bytes).unwrap()];
    let body = attach_multi_signer_hybrid_signatures(&req, &sigs).unwrap();
    let classical: Vec<Vec<u8>> = accs
        .iter()
        .enumerate()
        .map(|(i, a)| {
            sign_direct_signature(
                &a.private_key,
                &body,
                &req.auth_info_bytes,
                CHAIN_ID,
                10 + i as u64,
            )
            .unwrap()
        })
        .collect();
    let built = build(
        &accs,
        &[
            Some(ks[0].clone()),
            Some(ks[0].clone()),
            Some(ks[0].clone()),
        ],
        false,
    )
    .unwrap();
    assert_eq!(body, built.body_bytes);
    assert_eq!(
        classical,
        TxRaw::decode(built.tx_raw_bytes.as_slice())
            .unwrap()
            .signatures
    );
    // The bytes to sign ignore any hybrid extension already in the body.
    let again = multi_signer_hybrid_sign_bytes(
        &body,
        &req.auth_info_bytes,
        CHAIN_ID,
        &pubs,
        Some(SignBytesVersion::V2),
        false,
    )
    .unwrap();
    assert_eq!(again.sign_bytes, req.sign_bytes);
}

#[test]
fn distributed_flow_refuses_two_distinct_keys() {
    let (accs, ks) = (accounts(), keys());
    let err = request(
        &accs[..2],
        &[
            Some(ks[0].public_key.clone()),
            Some(ks[1].public_key.clone()),
        ],
    )
    .unwrap_err();
    assert_single_extension_refusal(err);
    // A request assembled by hand with two keys is refused at attach time too.
    let mut req = request(&accs[..1], &[Some(ks[0].public_key.clone())]).unwrap();
    req.pqc_public_keys.push(ks[1].public_key.clone());
    let sigs: Vec<Vec<u8>> = ks[..2]
        .iter()
        .map(|k| pqc_sign(&k.secret_key, &req.sign_bytes).unwrap())
        .collect();
    assert_single_extension_refusal(
        attach_multi_signer_hybrid_signatures(&req, &sigs).unwrap_err(),
    );
}

#[test]
fn attach_refuses_wrong_signatures() {
    let (accs, ks) = (accounts(), keys());
    let req = request(&accs[..2], &[Some(ks[0].public_key.clone()), None]);
    assert!(req.is_err(), "keyless refused without allow");
    let req = request(&accs[..1], &[Some(ks[0].public_key.clone())]).unwrap();
    let s: Vec<Vec<u8>> = ks
        .iter()
        .map(|k| pqc_sign(&k.secret_key, &req.sign_bytes).unwrap())
        .collect();
    let mut m = req.sign_bytes.clone();
    m.push(b'x');
    let other = pqc_sign(&ks[0].secret_key, &m).unwrap();
    for (name, sigs) in [
        ("missing", vec![]),
        ("extra", vec![s[0].clone(), s[0].clone()]),
        ("foreign", vec![s[2].clone()]),
        ("other bytes", vec![other]),
    ] {
        assert!(
            attach_multi_signer_hybrid_signatures(&req, &sigs).is_err(),
            "{name} admitted"
        );
    }
}

#[test]
fn weak_or_malformed_key_refused() {
    let (accs, ks) = (accounts(), keys());
    let mut weak = ks[1].public_key.clone();
    weak[32..].iter_mut().for_each(|b| *b = 0);
    let err = request(&accs[..1], &[Some(weak)]).unwrap_err();
    assert!(err.to_string().contains("all zero"), "{err}");
    let err = request(&accs[..1], &[Some(vec![1; 10])]).unwrap_err();
    assert!(err.to_string().contains("2592"), "{err}");
}

#[test]
fn chain_refusal_decodes_to_the_same_kind() {
    let log = "malformed PQC extension payload: 2 PQC hybrid signature extensions; a transaction \
               carries at most one";
    let e = qorechain::tx::decode_tx_error(24, "pqc", log).expect("refusal");
    assert_eq!(e.reason, PQC_SINGLE_HYBRID_EXTENSION_REASON);
    assert_eq!(e.kind(), Some(KIND_PQC_SINGLE_HYBRID_EXTENSION));
    assert!(e.to_string().contains(log), "{e}");
    let wrapped = qorechain::Error::Tx(e);
    assert_eq!(wrapped.kind(), Some(KIND_PQC_SINGLE_HYBRID_EXTENSION));
    // A text-only refusal (a failed simulation) is named too.
    let e = qorechain::tx::decode_refusal_text(&format!("rpc error: code = Unknown desc = {log}"))
        .expect("named");
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 24));
    assert_eq!(e.kind(), Some(KIND_PQC_SINGLE_HYBRID_EXTENSION));
    // The PQC multisig variant is a different refusal.
    let e = qorechain::tx::decode_tx_error(
        322,
        "pqc",
        "a transaction carries at most one PQC multisig extension",
    )
    .unwrap();
    assert_ne!(e.kind(), Some(KIND_PQC_SINGLE_HYBRID_EXTENSION));
}
