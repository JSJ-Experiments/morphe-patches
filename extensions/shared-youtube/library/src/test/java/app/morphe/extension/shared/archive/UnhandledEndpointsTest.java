package app.morphe.extension.shared.archive;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class UnhandledEndpointsTest {
    @Test
    public void normalizesAndDropsQueryStringsAndStreamHosts() {
        assertNull(UnhandledEndpoints.normalizeTarget("https://rr1---sn-abc.googlevideo.com/videoplayback?sig=SECRET"));
        assertNull(UnhandledEndpoints.normalizeTarget("https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg?sqp=123"));

        String[] yt = UnhandledEndpoints.normalizeTarget(
                "https://youtubei.googleapis.com/youtubei/v1/live_chat/get_live_chat?key=SECRET&prettyPrint=false");
        assertNotNull(yt);
        assertEquals("youtubei.googleapis.com", yt[0]);
        assertEquals("/youtubei/v1/live_chat/get_live_chat", yt[1]);
        assertFalse(yt[1].contains("SECRET"));

        String[] cdn = UnhandledEndpoints.normalizeTarget(
                "https://yt3.ggpht.com/ytc/AIdro_k1234567890=s176-c-k-c0x00ffffff-no-rj");
        assertNotNull(cdn);
        assertEquals("yt3.ggpht.com", cdn[0]);
        assertEquals("/*", cdn[1]);
    }

    @Test
    public void extractsTopLevelJsonKeysEvenWhenTruncated() {
        byte[] complete = "{\"responseContext\":{\"x\":1},\"contents\":[1,2],\"trackingParams\":\"abc\"}".getBytes();
        assertEquals(List.of("responseContext", "contents", "trackingParams"),
                UnhandledEndpoints.extractJsonKeys(complete));

        byte[] truncated = "{\"responseContext\":{\"nested\":{\"a\":1}},\"continuationContents\":{\"liveChat".getBytes();
        assertEquals(List.of("responseContext", "continuationContents"),
                UnhandledEndpoints.extractJsonKeys(truncated));
    }

    @Test
    public void extractsTopLevelProtobufFieldNumbersWithoutLeakingValues() {
        // field 1 (varint 42): 0x08 0x2a
        // field 9 (len-delimited "secret"): 0x4a 0x06 's' 'e' 'c' 'r' 'e' 't'
        // field 777 (len-delimited, truncated past buffer end): tag=(777<<3)|2 = 6218 -> 0xca 0x30, len=500 -> 0xf4 0x03
        byte[] proto = new byte[]{
                0x08, 0x2a,
                0x4a, 0x06, 's', 'e', 'c', 'r', 'e', 't',
                (byte) 0xca, 0x30, (byte) 0xf4, 0x03, 0x01, 0x02
        };
        assertEquals(List.of(1, 9, 777), UnhandledEndpoints.extractProtoFields(proto));
    }
}
