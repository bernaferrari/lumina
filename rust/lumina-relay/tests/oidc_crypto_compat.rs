// ECDSA compatibility fixtures from openidconnect 4.0.1 (MIT),
// src/core/jwk/tests.rs and src/jwt/tests.rs. Kept at the relay's actual
// dependency boundary so its p256/p384 migration remains covered by CI.
use base64::Engine;
use openidconnect::core::{CoreJsonWebKey, CoreJwsSigningAlgorithm};
use openidconnect::{JsonWebKey, SignatureVerificationError};

const TEST_EC_PUB_KEY_P256: &str = r#"{
        "kty": "EC",
        "kid": "bilbo.baggins@hobbiton.example",
        "use": "sig",
        "crv": "P-256",
        "x": "t6PHivOTggpaX9lkMkis2p8kMhy-CktJAFTz6atReZw",
        "y": "ODobXupKlD0DeM1yRd7bX4XFNBO1HOgCT1UCu0KY3lc"
    }"#;
const TEST_EC_PUB_KEY_P384: &str = r#"{
        "kty": "EC",
        "kid": "bilbo.baggins@hobbiton.example",
        "use": "sig",
        "crv" : "P-384",
        "x": "9ywsUbxX59kJXFRiWHcx97wRKNiF8Hc9F5wI08n8h2ek_qAl0veEc36k1Qz6KLiL",
        "y": "6PWlqjRbaV7V8ohDscM243IneuLZmxDGLiGNA1w69fQhEDsvZtKLUQ5KiHLgR3op"
    }"#;

fn verify_signature(
    key: &CoreJsonWebKey,
    alg: &CoreJwsSigningAlgorithm,
    signing_input: &str,
    signature_base64: &str,
) {
    let signature = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(signature_base64)
        .expect("failed to base64url decode");
    key.verify_signature(alg, signing_input.as_bytes(), &signature)
        .expect("signature verification failed");
    match key
        .verify_signature(
            alg,
            (signing_input.to_string() + "foobar").as_bytes(),
            &signature,
        )
        .expect_err("signature verification should fail")
    {
        SignatureVerificationError::CryptoError(_) => {}
        other => panic!("unexpected error: {:?}", other),
    }
}

fn verify_invalid_signature(
    key: &CoreJsonWebKey,
    alg: &CoreJwsSigningAlgorithm,
    signing_input: &str,
    signature_base64: &str,
) {
    let signature = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(signature_base64)
        .expect("failed to base64url decode");
    match key
        .verify_signature(alg, signing_input.as_bytes(), &signature)
        .expect_err("signature verification should fail")
    {
        SignatureVerificationError::CryptoError(_) => {}
        other => panic!("unexpected error: {:?}", other),
    }
}

#[test]
fn test_ecdsa_verification() {
    let key_p256: CoreJsonWebKey =
        serde_json::from_str(TEST_EC_PUB_KEY_P256).expect("deserialization failed");
    let key_p384: CoreJsonWebKey =
        serde_json::from_str(TEST_EC_PUB_KEY_P384).expect("deserialization failed");
    let pkcs1_signing_input = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImJpbGJvLmJhZ2dpbnNAaG9iYml0b24uZX\
                                   hhbXBsZSJ9.\
                                   SXTigJlzIGEgZGFuZ2Vyb3VzIGJ1c2luZXNzLCBGcm9kbywgZ29pbmcgb3V0IH\
                                   lvdXIgZG9vci4gWW91IHN0ZXAgb250byB0aGUgcm9hZCwgYW5kIGlmIHlvdSBk\
                                   b24ndCBrZWVwIHlvdXIgZmVldCwgdGhlcmXigJlzIG5vIGtub3dpbmcgd2hlcm\
                                   UgeW91IG1pZ2h0IGJlIHN3ZXB0IG9mZiB0by4";
    let signature_p256 =
        "EnKCtAHhzhqxV2GTr1VEurse2kQ7oHpFoVqM66sYGlmahDRGSlfrVAsGCzdLv66OS2Qf1zt6OPHX-5ZAkMgzlA";
    let signature_p384 = "B_9oDAabMasZ2Yt_cnAS21owaN0uWSInQBPxTqqiM3N3XjkksBRMGqguJLV5WoSMcvqgXwHTTQtbHGuh0Uf4g6LEr7XtO1T2KCttQR27d5YbvVZdORrzCm0Nsm1zkV-i";

    //test p256
    verify_signature(
        &key_p256,
        &CoreJwsSigningAlgorithm::EcdsaP256Sha256,
        pkcs1_signing_input,
        signature_p256,
    );

    //wrong algo should fail before ring validation
    if let Some(err) = key_p256
        .verify_signature(
            &CoreJwsSigningAlgorithm::EcdsaP384Sha384,
            pkcs1_signing_input.as_bytes(),
            signature_p256.as_bytes(),
        )
        .err()
    {
        let error_msg = "Key uses different CRV than JWT".to_string();
        match err {
            SignatureVerificationError::InvalidKey(msg) => {
                if msg != error_msg {
                    panic!("The error should be about different CRVs")
                }
            }
            _ => panic!("We should fail before actual validation"),
        }
    }
    // suppose we have alg specified correctly, but the signature given is actually a p384
    verify_invalid_signature(
        &key_p256,
        &CoreJwsSigningAlgorithm::EcdsaP256Sha256,
        pkcs1_signing_input,
        signature_p384,
    );

    //test p384
    verify_signature(
        &key_p384,
        &CoreJwsSigningAlgorithm::EcdsaP384Sha384,
        pkcs1_signing_input,
        signature_p384,
    );

    // suppose we have alg specified correctly, but the signature given is actually a p256
    verify_invalid_signature(
        &key_p384,
        &CoreJwsSigningAlgorithm::EcdsaP384Sha384,
        pkcs1_signing_input,
        signature_p256,
    );

    //wrong algo should fail before ring validation
    if let Some(err) = key_p384
        .verify_signature(
            &CoreJwsSigningAlgorithm::EcdsaP256Sha256,
            pkcs1_signing_input.as_bytes(),
            signature_p384.as_bytes(),
        )
        .err()
    {
        let error_msg = "Key uses different CRV than JWT".to_string();
        match err {
            SignatureVerificationError::InvalidKey(msg) => {
                if msg != error_msg {
                    panic!("The error should be about different CRVs")
                }
            }
            _ => panic!("We should fail before actual validation"),
        }
    }
}
