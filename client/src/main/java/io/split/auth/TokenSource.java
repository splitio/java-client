package io.split.auth;

/** Internal SDK token-source contract. Not for public use or implementation. */
public interface TokenSource {
    interface Fetcher {
        TokenResponse fetch() throws AuthError;
    }

    final class TokenResponse {
        private final String _jwt;
        private final Object _response;

        public TokenResponse(String jwt, Object response) {
            _jwt = jwt;
            _response = response;
        }

        public String jwt() {
            return _jwt;
        }

        public Object response() {
            return _response;
        }
    }

    Grant current() throws AuthError;

    Grant refresh(Grant stale) throws AuthError;

    void onRefresh(Runnable callback);
}
