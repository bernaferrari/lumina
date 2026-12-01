use axum::{
    Router,
    http::{HeaderMap, StatusCode, Uri, header},
    response::IntoResponse,
    routing::get,
};
use tokio::net::TcpListener;

include!(concat!(env!("OUT_DIR"), "/assets.rs"));

pub(crate) async fn start() -> anyhow::Result<String> {
    let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).await?;
    let address = listener.local_addr()?.to_string();
    let viewer_url = format!("http://{address}/");
    let app = Router::new().fallback(get(move |headers: HeaderMap, uri: Uri| {
        let host_matches =
            headers.get(header::HOST).and_then(|h| h.to_str().ok()) == Some(&address);
        async move {
            if !host_matches {
                return StatusCode::FORBIDDEN.into_response();
            }
            let path = if uri.path() == "/" {
                "/index.html"
            } else {
                uri.path()
            };
            match asset(path) {
                Some((mime, bytes)) => (
                    [
                        (header::CONTENT_TYPE, mime),
                        (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
                        (header::REFERRER_POLICY, "no-referrer"),
                        (header::X_FRAME_OPTIONS, "DENY"),
                    ],
                    bytes,
                )
                    .into_response(),
                None => StatusCode::NOT_FOUND.into_response(),
            }
        }
    }));
    tokio::spawn(async move {
        if let Err(error) = axum::serve(listener, app).await {
            tracing::error!("local viewer stopped: {error}");
        }
    });
    Ok(viewer_url)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_public_viewer_files_are_embedded() {
        for path in [
            "/index.html",
            "/install.html",
            "/sw.js",
            "/src/app.js",
            "/icons/icon-32.png",
        ] {
            let (_, content) = asset(path).expect("missing bundled viewer asset");
            assert!(!content.is_empty());
        }
        assert!(asset("/test/connect-form.test.mjs").is_none());
        assert!(asset("/v1/devices").is_none());
    }
}
