//! Self-signed identity for the PC. The SHA-256 fingerprint of the certificate goes into the
//! pairing QR code, and the phone pins it, so no certificate authority is involved.

use std::{error::Error, fs, path::Path, sync::Arc};

use rustls::{
    pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer},
    ServerConfig,
};
use sha2::{Digest, Sha256};
use tokio_rustls::TlsAcceptor;

pub struct Identity {
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
    /// Lower-case hex SHA-256 of the DER certificate.
    pub fingerprint: String,
}

pub fn load_or_create(dir: &Path) -> Result<Identity, Box<dyn Error>> {
    let cert_path = dir.join("cert.der");
    let key_path = dir.join("key.der");
    let (cert_der, key_der) = if cert_path.exists() && key_path.exists() {
        (fs::read(&cert_path)?, fs::read(&key_path)?)
    } else {
        let ck = rcgen::generate_simple_self_signed(vec!["transfer.local".to_string()])?;
        let cert = ck.cert.der().to_vec();
        let key = ck.key_pair.serialize_der();
        fs::write(&cert_path, &cert)?;
        fs::write(&key_path, &key)?;
        (cert, key)
    };
    let fingerprint = hex::encode(Sha256::digest(&cert_der));
    Ok(Identity { cert_der, key_der, fingerprint })
}

#[allow(deprecated)]
pub fn acceptor(id: &Identity) -> Result<TlsAcceptor, Box<dyn Error>> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let cfg = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from(id.cert_der.clone())],
            PrivateKeyDer::from(PrivatePkcs8KeyDer::from(id.key_der.clone())),
        )?;
    Ok(TlsAcceptor::from(Arc::new(cfg)))
}
