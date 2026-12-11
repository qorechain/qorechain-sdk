//! The readable authorization against the chain's vectors, and the network's choice.

use qorechain::{
    authorization_is_readable, cosmos_authorization_text, evm_authorization_text,
    format_wei_as_qor, RestClient,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

const TO: &str = "0x00000000000000000000000000000000000000aa";

#[test]
fn texts_match_the_chain_vectors() {
    let vectors: Vec<serde_json::Value> =
        serde_json::from_str(include_str!("fixtures/readable-authorization.json")).unwrap();
    let mut checked = 0;
    for v in &vectors {
        let s = |k: &str| v[k].as_str().unwrap();
        let digest: [u8; 32] = hex::decode(&s("digest")[2..]).unwrap().try_into().unwrap();
        let (c, a) = (s("chain"), s("account"));
        let got = match s("name") {
            "cosmos send" => {
                cosmos_authorization_text(c, a, "qor1recipient", "1500000uqor", 4, &digest)
            }
            "evm call" => {
                let data = [0xa9, 0x05, 0x9c, 0xbb, 1, 2];
                evm_authorization_text(c, a, TO, "1500000000000000000", &data, 50000, 2, &digest)
                    .unwrap()
            }
            "evm call, no value or data" => {
                evm_authorization_text(c, a, TO, "", &[], 21000, 0, &digest).unwrap()
            }
            "evm deploy" => {
                evm_authorization_text(c, a, "", "0", &[0x60, 0x80], 3_000_000, 1, &digest).unwrap()
            }
            _ => continue,
        };
        assert_eq!(got, s("text"), "{c} {}", s("name"));
        checked += 1;
    }
    assert_eq!(checked, 8);
}

#[test]
fn wei_amounts() {
    let f = |v| format_wei_as_qor(v).unwrap();
    assert_eq!(f("1"), "0.000000000000000001 QOR (1 wei)");
    assert_eq!(
        f("0010000000000000000000"),
        "10 QOR (10000000000000000000 wei)"
    );
    assert!(format_wei_as_qor("-1").is_err());
    assert!(format_wei_as_qor("0x1").is_err());
}

async fn serve(status: &'static str, body: &'static str) -> RestClient {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move {
        while let Ok((mut s, _)) = listener.accept().await {
            let mut buf = [0u8; 4096];
            let _ = s.read(&mut buf).await;
            let r = format!(
                "HTTP/1.1 {status}\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                body.len()
            );
            let _ = s.write_all(r.as_bytes()).await;
        }
    });
    RestClient::new(&url)
}

#[tokio::test]
async fn the_network_decides() {
    let on = serve(
        "200 OK",
        r#"{"features":[{"name":"aa-eth-sign-typed","enabled":true,"known":true,"staged":false},{"name":"aa-ed25519-sign-readable","enabled":false,"known":true,"staged":true}],"height":"1"}"#,
    )
    .await;
    let ask = |r, s, n| async move { authorization_is_readable(r, s, &vec![1u8; n]).await };
    assert!(ask(&on, "secp256k1", 20).await.unwrap());
    assert!(!ask(&on, "ed25519", 32).await.unwrap());
    assert!(!ask(&on, "secp256k1", 33).await.unwrap());
    assert!(ask(&on, "secp256k1", 5).await.is_err());
    let unlisted = serve("200 OK", r#"{"features":[],"height":"1"}"#).await;
    assert!(!ask(&unlisted, "secp256k1", 20).await.unwrap());
    let down = serve("503 Service Unavailable", "{}").await;
    assert!(ask(&down, "secp256k1", 20).await.is_err());
}
