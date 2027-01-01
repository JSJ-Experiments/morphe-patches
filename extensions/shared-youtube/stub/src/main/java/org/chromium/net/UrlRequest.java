package org.chromium.net;

@SuppressWarnings("unused")
public abstract class UrlRequest {
    public abstract static class Callback {
        public abstract void onRedirectReceived(UrlRequest r, UrlResponseInfo info, String location) throws Exception;
        public abstract void onResponseStarted(UrlRequest r, UrlResponseInfo info) throws Exception;
        public abstract void onReadCompleted(UrlRequest r, UrlResponseInfo info, java.nio.ByteBuffer data) throws Exception;
        public abstract void onSucceeded(UrlRequest r, UrlResponseInfo info);
        public abstract void onFailed(UrlRequest r, UrlResponseInfo info, CronetException error);
        public void onCanceled(UrlRequest r, UrlResponseInfo info) {}
    }

    public abstract static class Builder {
        public abstract Builder addHeader(String name, String value);
        public abstract UrlRequest build();
    }
}
