//! Independent verification of the pinned protocol core's signing format.
use x509_parser::prelude::FromDer;

#[test]
fn pairing_signatures_remain_der_p256_sha256() {
    let identity =
        starfire_core::pairing::ClientIdentity::generate("compatibility-fixture").unwrap();
    let message = b"bounded pairing signature fixture";
    let signature = identity.sign(message).unwrap();
    let (_, pem) = x509_parser::pem::parse_x509_pem(identity.cert_pem.as_bytes()).unwrap();
    let (_, cert) = x509_parser::certificate::X509Certificate::from_der(&pem.contents).unwrap();
    let verifier = ring::signature::UnparsedPublicKey::new(
        &ring::signature::ECDSA_P256_SHA256_ASN1,
        cert.public_key().subject_public_key.data.as_ref(),
    );
    assert!(verifier.verify(message, &signature).is_ok());
    assert!(verifier.verify(b"different message", &signature).is_err());
}

#[test]
fn network_control_response_is_capped_before_parsing() {
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::time::Duration;
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    let server = std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let mut request = [0u8; 512];
        assert!(
            stream.read(&mut request).unwrap() > 0,
            "expected an HTTP request"
        );
        stream.write_all(b"HTTP/1.1 200 OK\r\n\r\n").unwrap();
        // Ordinary whitespace is enough to exercise the receive boundary.
        let body = vec![b' '; starfire_core::discovery::MAX_HTTP_RESPONSE_BYTES + 1];
        let _ = stream.write_all(&body);
    });
    let response = starfire_core::discovery::http_get(
        "127.0.0.1",
        address.port(),
        "/pair",
        Duration::from_secs(3),
    );
    assert!(response.unwrap_err().to_string().contains("size limit"));
    server.join().unwrap();
}

#[test]
fn direct_control_parsers_enforce_the_same_body_limit() {
    let oversized = vec![b' '; starfire_core::xml::MAX_XML_BYTES + 1];
    assert!(starfire_core::xml::parse_flat(&oversized).is_err());
    assert!(starfire_core::serverinfo::ServerInfo::parse(&oversized).is_err());
    assert!(starfire_core::launch::parse_applist(&oversized).is_err());
}

#[test]
fn updated_xml_reader_preserves_control_text_entities() {
    let xml = br#"<root status_code="200"><hostname>A &amp; B &#67;</hostname></root>"#;
    assert_eq!(
        starfire_core::xml::parse_flat(xml).unwrap().get("hostname"),
        Some("A & B C")
    );
    assert_eq!(
        starfire_core::serverinfo::ServerInfo::parse(xml)
            .unwrap()
            .hostname
            .as_deref(),
        Some("A & B C")
    );
    let apps = starfire_core::launch::parse_applist(
        br#"<root><App><AppTitle>A &amp; B</AppTitle><ID>1</ID></App></root>"#,
    )
    .unwrap();
    assert_eq!(apps[0].title, "A & B");
}

#[test]
fn xml_text_nodes_keep_the_pinned_last_node_behavior() {
    let xml = br#"<root><hostname>A &amp; B<extension>inner</extension></hostname><part>old<empty/>new</part></root>"#;
    let flat = starfire_core::xml::parse_flat(xml).unwrap();
    assert_eq!(flat.get("hostname"), Some("A & B"));
    assert_eq!(flat.get("extension"), Some("inner"));
    assert_eq!(flat.get("part"), Some("new"));
    let info = starfire_core::serverinfo::ServerInfo::parse(xml).unwrap();
    assert_eq!(info.hostname.as_deref(), Some("A & B"));
    assert_eq!(info.fields.get("part").map(String::as_str), Some("new"));
}
