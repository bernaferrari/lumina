use super::*;

use aes::cipher::BlockCipherDecrypt;

/// RFC 2409 Second Oakley Group (1024-bit MODP), generator 2. macOS uses its
/// own 1024-bit group with the same shape.
const OAKLEY_GROUP_2: &str = "\
    FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74\
    020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437\
    4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED\
    EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF";

fn hex(text: &str) -> Vec<u8> {
    let text: String = text.split_whitespace().collect();
    (0..text.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&text[index..index + 2], 16).unwrap())
        .collect()
}

fn pattern(len: usize, multiplier: usize, offset: usize) -> Vec<u8> {
    (0..len)
        .map(|index| ((index * multiplier + offset) & 0xff) as u8)
        .collect()
}

/// Scripted server half of a stream; records what the client sends.
struct Script {
    server: std::io::Cursor<Vec<u8>>,
    client: Vec<u8>,
}

impl Script {
    fn new(server: Vec<u8>) -> Self {
        Self {
            server: std::io::Cursor::new(server),
            client: Vec::new(),
        }
    }
}

impl Read for Script {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.server.read(buf)
    }
}

impl Write for Script {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.client.extend_from_slice(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// The server half of the exchange, written independently of the client
/// code path: its own key pair, its own decryption.
pub(crate) struct TestServer {
    generator: u16,
    modulus: Vec<u8>,
    private: BoxedUint,
    public: Vec<u8>,
}

impl TestServer {
    pub(crate) fn oakley() -> Self {
        Self::with_modulus(2, hex(OAKLEY_GROUP_2))
    }

    /// DH commutes for any odd modulus, so a non-prime one still round-trips
    /// (used to exercise widths macOS does not send).
    fn with_modulus(generator: u16, modulus: Vec<u8>) -> Self {
        let bits = precision_bits(modulus.len());
        let odd = Odd::new(BoxedUint::from_be_slice(&modulus, bits).unwrap()).unwrap();
        let mut private_bytes = vec![0u8; modulus.len()];
        getrandom::fill(&mut private_bytes).unwrap();
        let private = BoxedUint::from_be_slice(&private_bytes, bits).unwrap();
        let g = BoxedUint::from_be_slice(&generator.to_be_bytes(), bits).unwrap();
        let public = fixed_width_be(&g.pow_mod(&private, &odd), modulus.len());
        Self {
            generator,
            modulus,
            private,
            public,
        }
    }

    pub(crate) fn challenge(&self) -> Vec<u8> {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&self.generator.to_be_bytes());
        bytes.extend_from_slice(&(self.modulus.len() as u16).to_be_bytes());
        bytes.extend_from_slice(&self.modulus);
        bytes.extend_from_slice(&self.public);
        bytes
    }

    pub(crate) fn response_len(&self) -> usize {
        CREDENTIAL_BLOCK_BYTES + self.modulus.len()
    }

    /// Decrypts the client's reply into the raw 128-byte credential block.
    pub(crate) fn decrypt(&self, response: &[u8]) -> [u8; CREDENTIAL_BLOCK_BYTES] {
        assert_eq!(response.len(), self.response_len());
        let (ciphertext, client_public) = response.split_at(CREDENTIAL_BLOCK_BYTES);
        let bits = precision_bits(self.modulus.len());
        let modulus = Odd::new(BoxedUint::from_be_slice(&self.modulus, bits).unwrap()).unwrap();
        let client_public = BoxedUint::from_be_slice(client_public, bits).unwrap();
        assert!(client_public < *modulus.as_ref());
        let shared = client_public.pow_mod(&self.private, &modulus);
        let key = md5::compute(fixed_width_be(&shared, self.modulus.len())).0;
        let cipher = Aes128::new(&Key::<Aes128>::from(key));
        let mut plaintext: [u8; CREDENTIAL_BLOCK_BYTES] = ciphertext.try_into().unwrap();
        for chunk in plaintext.as_chunks_mut::<16>().0 {
            let mut block = Block::<Aes128>::from(*chunk);
            cipher.decrypt_block(&mut block);
            chunk.copy_from_slice(&block);
        }
        plaintext
    }

    /// Decrypts and splits the reply into the NUL-terminated username and
    /// password, as macOS reads them.
    pub(crate) fn credentials(&self, response: &[u8]) -> (String, String) {
        let plaintext = self.decrypt(response);
        (
            nul_terminated(&plaintext[..CREDENTIAL_FIELD_BYTES]),
            nul_terminated(&plaintext[CREDENTIAL_FIELD_BYTES..]),
        )
    }
}

fn nul_terminated(field: &[u8]) -> String {
    let end = field
        .iter()
        .position(|byte| *byte == 0)
        .expect("field is NUL-terminated");
    String::from_utf8(field[..end].to_vec()).unwrap()
}

fn run_client(server: &TestServer, username: &str, password: &str) -> Vec<u8> {
    let mut stream = Script::new(server.challenge());
    authenticate_ard(&mut stream, username, password).unwrap();
    stream.client
}

fn challenge_bytes(generator: u16, modulus: &[u8], public: &[u8]) -> Vec<u8> {
    let mut bytes = Vec::new();
    bytes.extend_from_slice(&generator.to_be_bytes());
    bytes.extend_from_slice(&(modulus.len() as u16).to_be_bytes());
    bytes.extend_from_slice(modulus);
    bytes.extend_from_slice(public);
    bytes
}

/// Runs the client against raw server bytes and returns its error. The
/// client must not have written anything.
fn rejection(server: Vec<u8>) -> LuminaError {
    let mut stream = Script::new(server);
    let error = authenticate_ard(&mut stream, "user", "password").unwrap_err();
    assert!(stream.client.is_empty(), "nothing sent on rejection");
    error
}

fn assert_parameters_rejected(server: Vec<u8>, needle: &str) {
    match rejection(server) {
        LuminaError::Auth(message) => assert!(
            message.contains(needle),
            "expected {needle:?} in {message:?}"
        ),
        other => panic!("expected an Auth rejection containing {needle:?}, got {other:?}"),
    }
}

fn oakley_with_public(public: Vec<u8>) -> Vec<u8> {
    challenge_bytes(2, &hex(OAKLEY_GROUP_2), &public)
}

fn modulus_minus(delta: u8) -> Vec<u8> {
    let mut value = hex(OAKLEY_GROUP_2);
    let last = value.len() - 1;
    value[last] -= delta; // the group prime ends in 0xff
    value
}

#[test]
fn known_vector_matches_independent_reference() {
    // Computed outside this crate: Python pow() for the DH values, hashlib
    // MD5, and `openssl enc -aes-128-ecb -nopad` for the ciphertext.
    let server_public = hex(
        "3a084056940750b07b0959ab680696aea53273af98c580ef83edcfa80b9de7f3\
         548646284ccc9588d4a60dab24ce4aa7f8b40fb2baebdd8ff6f3a860fbdefa7a\
         d632c6c95e5fba12e2d69d79071a826985f8c1a1ea5d749a66120cf4fd5c4a35\
         7d28b999502c64b17f55e6625bddededfbb504c098fe06395357c7329cc376cb",
    );
    let client_public = hex(
        "7b1d7d3188d79522e49e1ef8a54a32403fa559965ff46561a8d12fc1f79273e7\
         0b2c6ea601992ec15910b87dffa610904bdbc2bdd35b13c95a0d7cb40a0d6272\
         0f4a904259982b507d9981f4eedb7371db1336d26e29d58e2d2da00d7928a64c\
         adc4eb683c04df21ac4f5f71174805326a640a789679de2fc1b3ed28d2c9ba71",
    );
    let ciphertext = hex(
        "a08e8b184c1e73cb427af5091213df67e1bdaf7a8efbb2828d73ec0800b1e79b\
         663105701605cac0c3465be5f4f805ebf59e922ad322aa11478486d33a108324\
         fa531c5b186229d47da5bff77ee82d7e67af86eae22de0a4bb598b4c687a00a6\
         dd3891c774b61b7ff5445f0ba970f9150434bd8725a33cd6b895a2a03b4b26f8",
    );
    let challenge = ArdChallenge::parse(2, &hex(OAKLEY_GROUP_2), &server_public).unwrap();
    let private_key = pattern(128, 7, 3);
    let fill: [u8; 128] = pattern(128, 13, 1).try_into().unwrap();
    let credentials = credential_block("alice", "correct horse", fill).unwrap();
    let response = challenge.respond(&private_key, &credentials).unwrap();
    assert_eq!(&response[..128], &ciphertext[..]);
    assert_eq!(&response[128..], &client_public[..]);
}

#[test]
fn credential_block_layout() {
    let fill = [0xa5u8; 128];
    let block = credential_block("bob", "pw", fill).unwrap();
    assert_eq!(&block[..4], b"bob\0");
    assert!(block[4..64].iter().all(|byte| *byte == 0xa5));
    assert_eq!(&block[64..67], b"pw\0");
    assert!(block[67..].iter().all(|byte| *byte == 0xa5));
}

#[test]
fn server_recovers_credentials() {
    let server = TestServer::oakley();
    let sent = run_client(&server, "alice", "s3cret pässword");
    assert_eq!(sent.len(), 128 + 128, "ciphertext then public key");
    assert_eq!(
        server.credentials(&sent),
        ("alice".to_string(), "s3cret pässword".to_string())
    );
}

#[test]
fn padding_and_key_are_fresh_per_attempt() {
    let server = TestServer::oakley();
    let first = run_client(&server, "alice", "pw");
    let second = run_client(&server, "alice", "pw");
    assert_ne!(first[..128], second[..128], "ciphertext");
    assert_ne!(first[128..], second[128..], "client public key");
    let first_plain = server.decrypt(&first);
    let second_plain = server.decrypt(&second);
    // Same strings, different fill after each NUL.
    assert_eq!(first_plain[..6], second_plain[..6]);
    assert_ne!(first_plain[6..64], second_plain[6..64]);
    assert_ne!(first_plain[67..], second_plain[67..]);
}

#[test]
fn empty_and_maximum_length_credentials_round_trip() {
    let server = TestServer::oakley();
    let sent = run_client(&server, "", "");
    assert_eq!(server.credentials(&sent), (String::new(), String::new()));

    let user = "u".repeat(MAX_CREDENTIAL_BYTES);
    let password = "p".repeat(MAX_CREDENTIAL_BYTES);
    let sent = run_client(&server, &user, &password);
    assert_eq!(server.credentials(&sent), (user, password));
}

#[test]
fn widths_that_are_not_limb_multiples_round_trip() {
    for key_bytes in [129usize, 130, 255, MAX_KEY_BYTES] {
        let mut modulus = pattern(key_bytes, 31, 7);
        modulus[0] = 0xc3;
        modulus[key_bytes - 1] |= 1;
        let server = TestServer::with_modulus(5, modulus);
        let sent = run_client(&server, "wide", "key");
        assert_eq!(sent.len(), 128 + key_bytes);
        assert_eq!(
            server.credentials(&sent),
            ("wide".to_string(), "key".to_string()),
            "key length {key_bytes}"
        );
    }
}

#[test]
fn overlong_credentials_are_rejected_before_reading() {
    let server = TestServer::oakley();
    let long = "x".repeat(MAX_CREDENTIAL_BYTES + 1);
    // Multi-byte UTF-8: 32 * 2 bytes = 64 bytes, one too many.
    let long_utf8 = "é".repeat(32);
    for (user, password) in [
        (long.as_str(), "pw"),
        ("user", long.as_str()),
        (long_utf8.as_str(), "pw"),
    ] {
        let mut stream = Script::new(server.challenge());
        let error = authenticate_ard(&mut stream, user, password).unwrap_err();
        assert!(matches!(error, LuminaError::InvalidInput(_)), "{error:?}");
        assert_eq!(stream.server.position(), 0, "challenge left unread");
        assert!(stream.client.is_empty());
    }
}

#[test]
fn credentials_containing_nul_are_rejected() {
    let server = TestServer::oakley();
    for (user, password) in [("us\0er", "pw"), ("user", "p\0w")] {
        let mut stream = Script::new(server.challenge());
        let error = authenticate_ard(&mut stream, user, password).unwrap_err();
        assert!(matches!(error, LuminaError::InvalidInput(_)), "{error:?}");
        assert!(stream.client.is_empty());
    }
}

#[test]
fn key_length_out_of_range_is_rejected_before_allocating() {
    // Only the 4-byte header is present: a rejection that reads further
    // would surface as a transport error instead.
    for key_bytes in [0u16, 1, 16, 127, 1025, 4096, u16::MAX] {
        let mut header = vec![0, 2];
        header.extend_from_slice(&key_bytes.to_be_bytes());
        assert_parameters_rejected(header, "key length");
    }
}

#[test]
fn modulus_zero_one_short_and_even_are_rejected() {
    let public = pattern(128, 3, 1);
    let mut one = vec![0u8; 128];
    one[127] = 1;
    let mut short = hex(OAKLEY_GROUP_2);
    short[0] = 0;
    for modulus in [vec![0u8; 128], one, short] {
        assert_parameters_rejected(challenge_bytes(2, &modulus, &public), "shorter");
    }
    assert_parameters_rejected(challenge_bytes(2, &modulus_minus(1), &public), "even");
}

#[test]
fn generator_zero_and_one_are_rejected() {
    let public = pattern(128, 3, 1);
    for generator in [0u16, 1] {
        assert_parameters_rejected(
            challenge_bytes(generator, &hex(OAKLEY_GROUP_2), &public),
            "generator",
        );
    }
}

#[test]
fn degenerate_server_public_keys_are_rejected() {
    let mut one = vec![0u8; 128];
    one[127] = 1;
    let cases = [
        vec![0u8; 128],      // 0
        one,                 // 1
        modulus_minus(1),    // p - 1
        hex(OAKLEY_GROUP_2), // p
        vec![0xffu8; 128],   // > p
    ];
    for public in cases {
        assert_parameters_rejected(oakley_with_public(public), "outside");
    }
}

#[test]
fn boundary_server_public_keys_are_accepted() {
    let mut two = vec![0u8; 128];
    two[127] = 2;
    for public in [two, modulus_minus(2)] {
        let mut stream = Script::new(oakley_with_public(public));
        authenticate_ard(&mut stream, "user", "pw").unwrap();
        assert_eq!(stream.client.len(), 256);
    }
}

#[test]
fn truncated_challenge_is_a_transport_error() {
    let full = TestServer::oakley().challenge();
    for len in [0, 3, 4, 4 + 127, full.len() - 1] {
        let error = rejection(full[..len].to_vec());
        assert!(
            matches!(error, LuminaError::Transport(_)),
            "len {len}: {error:?}"
        );
    }
}

#[test]
fn parse_rejects_mismatched_public_key_length() {
    let error = ArdChallenge::parse(2, &hex(OAKLEY_GROUP_2), &[2u8; 127]).unwrap_err();
    assert!(matches!(error, LuminaError::Auth(_)), "{error:?}");
}

#[test]
fn respond_rejects_zero_or_wrong_size_private_key() {
    let server = TestServer::oakley();
    let challenge = ArdChallenge::parse(2, &server.modulus, &server.public).unwrap();
    let credentials = credential_block("u", "p", [0; 128]).unwrap();
    assert!(challenge.respond(&[0u8; 128], &credentials).is_err());
    assert!(challenge.respond(&[1u8; 127], &credentials).is_err());
}
