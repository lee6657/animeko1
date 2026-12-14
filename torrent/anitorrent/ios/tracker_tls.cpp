#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>
#include <openssl/ssl.h>

#include <memory>
#include <type_traits>

#ifndef TORRENT_USE_OPENSSL
#error "iPhone HTTPS trackers require a libtorrent build with OpenSSL"
#endif

namespace {
template<class T>
auto owned(T value) {
    return std::unique_ptr<std::remove_pointer_t<T>, decltype(&CFRelease)>(value, CFRelease);
}

bool appendCertificate(CFMutableArrayRef chain, X509* certificate) {
    unsigned char* der = nullptr;
    const int length = i2d_X509(certificate, &der);
    if (length <= 0) return false;
    auto data = owned(CFDataCreate(nullptr, der, length));
    OPENSSL_free(der);
    if (!data) return false;
    auto parsed = owned(SecCertificateCreateWithData(nullptr, data.get()));
    if (!parsed) return false;
    CFArrayAppendValue(chain, parsed.get());
    return true;
}

bool trusted(X509_STORE_CTX* context) {
    auto* ssl = static_cast<SSL*>(X509_STORE_CTX_get_ex_data(context, SSL_get_ex_data_X509_STORE_CTX_idx()));
    if (!ssl) return false;
    // libtorrent's setup_ssl_hostname sets this from the URL before the handshake.
    const char* host = SSL_get_servername(ssl, TLSEXT_NAMETYPE_host_name);
    if (!host || !*host) return false;
    auto name = owned(CFStringCreateWithCString(nullptr, host, kCFStringEncodingUTF8));
    if (!name) return false;
    auto policy = owned(SecPolicyCreateSSL(true, name.get()));
    if (!policy) return false;

    auto chain = owned(CFArrayCreateMutable(nullptr, 0, &kCFTypeArrayCallBacks));
    X509* leaf = X509_STORE_CTX_get0_cert(context);
    if (!chain || !leaf || !appendCertificate(chain.get(), leaf)) return false;
    auto* intermediates = X509_STORE_CTX_get0_untrusted(context);
    for (int i = 0; i < sk_X509_num(intermediates); ++i) {
        auto* cert = sk_X509_value(intermediates, i);
        if (cert != leaf && !appendCertificate(chain.get(), cert)) return false;
    }

    SecTrustRef raw = nullptr;
    if (SecTrustCreateWithCertificates(chain.get(), policy.get(), &raw) != errSecSuccess) return false;
    auto trust = owned(raw);
    // Do not let a tracker initiate extra AIA requests on libtorrent's network thread.
    return trust && SecTrustSetNetworkFetchAllowed(trust.get(), false) == errSecSuccess
        && SecTrustEvaluateWithError(trust.get(), nullptr);
}
}

extern "C" int ani_verify_tracker(X509_STORE_CTX* context, void*) {
    const bool ok = trusted(context);
    X509_STORE_CTX_set_error(context, ok ? X509_V_OK : X509_V_ERR_APPLICATION_VERIFICATION);
    return ok;
}
