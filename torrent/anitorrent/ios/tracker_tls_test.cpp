#include <openssl/err.h>
#include <openssl/ssl.h>
#include <cassert>
#include <cstdio>

extern "C" int ani_verify_tracker(X509_STORE_CTX*, void*);

// Use the same trust policy as the device. No private keys or CA installation.
int main() {
    auto* ctx = SSL_CTX_new(TLS_client_method());
    assert(ctx);
    SSL_CTX_set_verify(ctx, SSL_VERIFY_PEER, nullptr);
    SSL_CTX_set_cert_verify_callback(ctx, ani_verify_tracker, nullptr);
    auto* conn = BIO_new_ssl_connect(ctx);
    assert(conn);
    SSL* ssl = nullptr;
    BIO_get_ssl(conn, &ssl);
    assert(ssl && SSL_set_tlsext_host_name(ssl, "github.com"));
    BIO_set_conn_hostname(conn, "github.com:443");
    if (BIO_do_connect(conn) <= 0 || BIO_do_handshake(conn) <= 0) {
        ERR_print_errors_fp(stderr);
        return 1;
    }
    assert(SSL_get_verify_result(ssl) == X509_V_OK);

    // Evaluate the exact same leaf and intermediates under two different hostnames.
    auto* check = X509_STORE_CTX_new();
    assert(check && X509_STORE_CTX_init(check, SSL_CTX_get_cert_store(ctx),
        SSL_get0_peer_certificate(ssl), SSL_get_peer_cert_chain(ssl)));
    auto* other = SSL_new(ctx);
    assert(other);
    SSL_set_connect_state(other);
    assert(X509_STORE_CTX_set_ex_data(check, SSL_get_ex_data_X509_STORE_CTX_idx(), other));
    assert(ani_verify_tracker(check, nullptr) == 0);
    assert(SSL_set_tlsext_host_name(other, "github.com"));
    assert(ani_verify_tracker(check, nullptr) == 1);
    assert(SSL_set_tlsext_host_name(other, "wrong-host.invalid"));
    assert(ani_verify_tracker(check, nullptr) == 0);
    X509_STORE_CTX_free(check);
    SSL_free(other);
    BIO_free_all(conn);
    SSL_CTX_free(ctx);
    std::puts("TLS trust and hostname verification passed");
}
