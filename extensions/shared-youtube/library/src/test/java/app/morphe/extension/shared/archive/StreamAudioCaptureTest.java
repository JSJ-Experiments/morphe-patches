package app.morphe.extension.shared.archive;

import org.junit.Test;

import static org.junit.Assert.*;

public class StreamAudioCaptureTest {

    @Test
    public void classifiesAudioAndVideoItags() {
        assertEquals(AudioItags.CONTAINER_WEBM, AudioItags.containerForItag(251));
        assertEquals(AudioItags.CONTAINER_WEBM, AudioItags.containerForItag(250));
        assertEquals(AudioItags.CONTAINER_WEBM, AudioItags.containerForItag(249));
        assertEquals(AudioItags.CONTAINER_WEBM, AudioItags.containerForItag(774));
        assertEquals(AudioItags.CONTAINER_M4A, AudioItags.containerForItag(140));
        assertEquals(AudioItags.CONTAINER_M4A, AudioItags.containerForItag(141));
        assertEquals(AudioItags.CONTAINER_M4A, AudioItags.containerForItag(139));
        assertEquals(AudioItags.CONTAINER_M4A, AudioItags.containerForItag(599));

        assertFalse(AudioItags.isAudioItag(18));
        assertFalse(AudioItags.isAudioItag(137));
        assertFalse(AudioItags.isAudioItag(248));
        assertFalse(AudioItags.isAudioItag(313));
        assertFalse(AudioItags.isAudioItag(399));
        assertFalse(AudioItags.isAudioItag(-1));
    }

    @Test
    public void classifiesUmpAndPlainStreamUrlsWithPathDelimiterChecks() {
        assertTrue(StreamAudioCapture.isUmpMediaUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=123&sabr=1&c=ANDROID"));
        assertTrue(StreamAudioCapture.isUmpMediaUrl(
                "https://rr2---sn-abc.googlevideo.com/videoplayback?itag=251&ump=1&range=0-1000"));
        assertTrue(StreamAudioCapture.isUmpMediaUrl(
                "https://rr3---sn-abc.googlevideo.com/initplayback?source=youtube&c=ANDROID"));

        assertFalse(StreamAudioCapture.isUmpMediaUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback_extra?sabr=1"));
        assertFalse(StreamAudioCapture.isUmpMediaUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=251&range=0-1000"));
        assertFalse(StreamAudioCapture.isUmpMediaUrl(
                "https://www.youtube.com/youtubei/v1/player?sabr=1"));
        assertFalse(StreamAudioCapture.isUmpMediaUrl(
                "https://evilgooglevideo.com/videoplayback?sabr=1"));

        assertTrue(StreamAudioCapture.isGoogleVideoPlaybackUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=251&range=0-1000"));
        assertFalse(StreamAudioCapture.isGoogleVideoPlaybackUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback2?itag=251"));
        assertFalse(StreamAudioCapture.isGoogleVideoPlaybackUrl(
                "https://rr1---sn-abc.googlevideo.com/initplayback?source=youtube"));
    }

    @Test
    public void parsesQueryParametersRangesAndAuthoritativeVideoIds() {
        String url = "https://rr1.googlevideo.com/videoplayback?id=o-AK123&itag=251&clen=4567890&dur=214.521&range=65536-131071&c=ANDROID_VR";
        assertEquals("o-AK123", StreamAudioCapture.extractQueryParam(url, "id"));
        assertEquals("251", StreamAudioCapture.extractQueryParam(url, "itag"));
        assertEquals("ANDROID_VR", StreamAudioCapture.extractQueryParam(url, "c"));
        assertNull(StreamAudioCapture.extractQueryParam(url, "sabr"));

        // Authoritative videoId lookup must NOT guess when unregistered
        assertNull(StreamAudioCapture.resolveAuthoritativeVideoId(url));
        StreamAudioCapture.registerStreamUrl(url, "dQw4w9WgXcQ");
        assertEquals("dQw4w9WgXcQ", StreamAudioCapture.resolveAuthoritativeVideoId(url));
        assertEquals("abcDEF123_-", StreamAudioCapture.resolveAuthoritativeVideoId(
                "https://rr1.googlevideo.com/videoplayback?docid=abcDEF123_-&itag=251"));

        // Range parameter must be explicit (absent -> -1 so HTTP Range: header requests don't overwrite offset 0)
        assertEquals(65536L, StreamAudioCapture.parseRangeStart("65536-131071"));
        assertEquals(0L, StreamAudioCapture.parseRangeStart("0-"));
        assertEquals(-1L, StreamAudioCapture.parseRangeStart(null));
        assertEquals(-1L, StreamAudioCapture.parseRangeStart(""));
        assertEquals(-1L, StreamAudioCapture.parseRangeStart("-100-200"));
        assertEquals(-1L, StreamAudioCapture.parseRangeStart("bad"));

        assertEquals(214521L, StreamAudioCapture.parseDurationParamMs("214.521"));
        assertEquals(0L, StreamAudioCapture.parseDurationParamMs("invalid"));
    }

    @Test
    public void enforcesSafeVideoIdValidation() {
        assertTrue(AudioSegmentStore.isSafeVideoId("dQw4w9WgXcQ"));
        assertTrue(AudioSegmentStore.isSafeVideoId("abc_123-XYZ"));
        assertFalse(AudioSegmentStore.isSafeVideoId("../etc/passwd"));
        assertFalse(AudioSegmentStore.isSafeVideoId("a/b"));
        assertFalse(AudioSegmentStore.isSafeVideoId(""));
        assertFalse(AudioSegmentStore.isSafeVideoId(null));
    }

    @Test public void knownTracksSkipOnlyCoveredQualityAndVariant() {
        StreamAudioCapture.refreshServerSnapshot();
        StreamAudioCapture.markServerKnown("track", "", 140);
        assertTrue(StreamAudioCapture.covered("track", "", 249));
        assertTrue(StreamAudioCapture.covered("track", "", 140));
        assertFalse(StreamAudioCapture.covered("track", "", 251));
        assertFalse(StreamAudioCapture.covered("track", "lang=en", 249));
        assertFalse(StreamAudioCapture.covered("other", "", 249));
        StreamAudioCapture.refreshServerSnapshot();
        assertFalse(StreamAudioCapture.covered("track", "", 249));
    }
}
