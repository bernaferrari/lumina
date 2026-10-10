//! Asks a computer to let this device in, then prints the answer (never the credential).
//! Usage: ask_probe <host:port> [device name]
#[tokio::main]
async fn main() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let mut args = std::env::args().skip(1);
    let remote: std::net::SocketAddr = args.next().expect("host:port").parse().expect("address");
    let name = args.next().unwrap_or_else(|| "Ask probe".into());
    if let Ok(after) = std::env::var("ASK_CANCEL_AFTER_SECS") {
        let pending = lumina_transport::access::begin_access(remote, &name, std::time::Duration::from_secs(70))
            .await
            .expect("ask");
        tokio::time::sleep(std::time::Duration::from_secs(after.parse().unwrap_or(3))).await;
        pending.connection().close(0, b"access withdrawn");
        tokio::time::sleep(std::time::Duration::from_millis(500)).await;
        println!("withdrawn");
        return;
    }
    match lumina_transport::access::request_access(
        remote,
        &name,
        std::time::Duration::from_secs(70),
    )
    .await
    {
        Ok(outcome) => {
            let d = outcome.decision;
            println!(
                "granted={} host={} device_id={:?} scopes={:?} message={:?} cert_code_hex={}",
                d.granted,
                d.host_name,
                d.device_id,
                d.scopes,
                d.message,
                &lumina_crypto::cert_fingerprint_hex(&outcome.certificate)[..10]
            );
            if let Some(credential) = d.credential {
                std::fs::write("/tmp/rev/ask_credential.txt", credential).unwrap();
            }
        }
        Err(error) => println!("error: {error}"),
    }
}
