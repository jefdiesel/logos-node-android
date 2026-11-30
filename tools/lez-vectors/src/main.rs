//! Golden vectors from the real LEZ crates, one run per LEZ tag (gen.sh). The app re-computes each of
//! them by hand (app/lez04.py, app/names/names.js, Argon2id.kt) and its tests compare: tests/lez_versions_test.py.
//! Only fixed, public test inputs (the BIP-39 test phrase, constant byte patterns); no real key.
use key_protocol::key_management::{key_tree::KeyTreePublic, secret_holders::SeedHolder};
use lee_core::{account::AccountId, program::PdaSeed};
use serde_json::{Value, json};

/// BIP-39's own published test phrase (all-zero entropy): never a real wallet.
const PHRASE: &str = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

fn tree_ids() -> Vec<Value> {
    let mnemonic = bip39::Mnemonic::parse(PHRASE).expect("the BIP-39 test phrase");
    let seed = SeedHolder::from_mnemonic(&mnemonic, "");
    let mut tree = KeyTreePublic::new(&seed);
    for _ in 0..4 {
        tree.generate_new_node_layered();
    }
    tree.key_map
        .iter()
        .map(|(index, node)| json!({"index": format!("{index:?}"), "account": node.account_id().to_string()}))
        .collect()
}

fn pda() -> Value {
    let program = AccountId::new([3; 32]);
    let seed = PdaSeed::new([9; 32]);
    let id = AccountId::for_public_pda(&program, &seed);
    json!({"program_hex": hex::encode([3u8; 32]), "seed_hex": hex::encode([9u8; 32]),
           "account": id.to_string(), "account_hex": hex::encode(id.value())})
}

/// Up to v0.4.0-rc3: a public account's id is Sha256(prefix || public key); signers sign the message hash.
#[cfg(feature = "plain_signed")]
fn specific() -> Value {
    let sk = lee::PrivateKey::try_new([7; 32]).expect("a valid test scalar");
    let pk = lee::PublicKey::new_from_private_key(&sk);
    let id = AccountId::from(&pk);
    json!({"public_id": {"public_key_hex": hex::encode(pk.value()), "account": id.to_string(), "account_hex": hex::encode(id.value())}})
}

/// From v0.4.0-rc4: a public account's id comes from its nonce-0 key commitment, and every signer signs
/// Sha256(KEYED_PREFIX || message hash || next keys) (v0.4.0), from v0.4.1 with the zone after the prefix
/// (the chain's, getZoneId).
#[cfg(any(feature = "keyed", feature = "zone_bound"))]
fn specific() -> Value {
    use std::collections::BTreeMap;

    use lee::signature::{PublicAccountSecret, initial_key, public_account_id};
    use lee_core::{account::{Actor, Nonce}, signing_key::{KeyType, SigningKeyState}};

    let secret = PublicAccountSecret::new([7; 32]);
    let k0 = initial_key(&secret);
    let id = public_account_id(&secret);
    assert_eq!(AccountId::for_initial_key(&k0), Some(id));

    // the crate's own pinned test message (public_transaction/message.rs, pinned_message)
    let to = Actor::new(AccountId::new([42; 32]), AccountId::new([0; 32]));
    let message = lee::public_transaction::Message::new_preserialized(
        to, vec![0], [(to, lee::Authority::Signer)], BTreeMap::from([(to.account_id, Nonce(1))]), None);
    let key = |n: u8| SigningKeyState { key_type: KeyType::Schnorr, key_commitment: [n; 32] };
    #[cfg(feature = "zone_bound")]
    let keyed = |zone: [u8; 32], next: &[SigningKeyState]| hex::encode(message.message_with_keys(&zone, next));
    #[cfg(feature = "keyed")]
    let keyed = |_zone: [u8; 32], next: &[SigningKeyState]| hex::encode(message.message_with_keys(next));
    let zones: &[[u8; 32]] = if cfg!(feature = "zone_bound") { &[[0; 32], [0x5a; 32]] } else { &[[0; 32]] };
    let mut cases = vec![];
    for zone in zones {
        for next in [vec![7u8], vec![1, 2, 3]] {
            let keys: Vec<_> = next.iter().map(|n| key(*n)).collect();
            cases.push(json!({"zone_hex": if cfg!(feature = "zone_bound") { Some(hex::encode(zone)) } else { None },
                              "next": next, "signed_hex": keyed(*zone, &keys)}));
        }
    }
    json!({
        "public_id": {"key_type": 0, "key_commitment_hex": hex::encode(k0.key_commitment),
                      "account": id.to_string(), "account_hex": hex::encode(id.value())},
        "keyed_message": {
            "message_bytes_hex": hex::encode(message.to_bytes()),
            "cases": cases
        }
    })
}

fn main() {
    let out = json!({
        "lez_tag": std::env::var("LEZ_TAG").unwrap_or_default(),
        "made_by": "tools/lez-vectors (gen.sh) against the LEZ crates at lez_tag",
        "phrase": PHRASE,
        "pda": pda(),
        "tree": tree_ids(),
        "specific": specific(),
    });
    println!("{}", serde_json::to_string_pretty(&out).expect("json"));
}
