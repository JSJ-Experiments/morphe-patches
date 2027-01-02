package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ArchiveTextTest {
    private static final String VIDEO = "abcdefghijk";
    private static final String URL = "https://www.youtube.com/api/timedtext?v="+VIDEO+"&signature=SECRET";

    @Test public void orderedAndBoundToVideo() throws Exception {
        JSONArray list=new JSONArray();
        for (String lang:new String[]{"en","es","ru","ja","fr","ja"}) {
            list.put(new JSONObject().put("languageCode",lang).put("vssId","."+lang)
                    .put("kind",lang.equals("ru")?"asr":"").put("baseUrl",URL));
        }
        JSONObject data=new JSONObject().put("captions",new JSONObject().put("playerCaptionsTracklistRenderer",
                new JSONObject().put("captionTracks",list).put("audioTracks",new JSONArray().put(
                        new JSONObject().put("defaultCaptionTrackIndex",1)))));
        var choices=ArchiveText.tracks(data,VIDEO,".ja");
        assertEquals(5,choices.size());
        assertEquals("ja",choices.get(0).language());
        assertEquals("es",choices.get(1).language());
        assertEquals("ru",choices.get(2).language());
        assertEquals("en",choices.get(3).language());
        assertTrue(ArchiveText.tracks(data,"different","").isEmpty());
        assertNull(ArchiveText.timedUrl(URL.replace("www.youtube.com","www.youtube.com.example.org"),VIDEO));
        assertNull(ArchiveText.timedUrl(URL+"&v=abc",VIDEO));
    }

    @Test public void metadataIsAllowlisted() throws Exception {
        String publicLink="https://example.com/artist?ref=yt";
        JSONObject d=new JSONObject().put("videoId",VIDEO).put("title","Title").put("visitorData","SECRET")
                .put("viewCount","910").put("shortDescription","desc "+publicLink);
        var fields=ArchiveText.metadata(new JSONObject().put("videoDetails",d),VIDEO);
        assertFalse(fields.toString().contains("SECRET"));
        assertEquals("desc "+publicLink,fields.getString("description"));
        assertEquals("910",fields.getString("viewCount"));
        assertFalse(fields.has("likes"));
    }

    @Test public void cuesPreservePositionAndUnknownDuration() throws Exception {
        var lines=ArchiveText.cues(new JSONObject("{\"events\":[{\"tStartMs\":2000,\"segs\":[{\"utf8\":\"one \"},{\"utf8\":\"two\"}]}]}"));
        assertEquals(1,lines.size());
        assertEquals("one two",lines.get(0).text());
        assertEquals(2000,lines.get(0).start());
        assertEquals(-1,lines.get(0).duration());
        assertEquals(50,PlaybackContext.percent(4,8));
        assertEquals(-1,PlaybackContext.percent(4,0));
    }

    @Test public void nativeCatalogAndManualSelectionOutrankFallback() {
        var nativeTrack=new ArchiveText.Track(".fr","fr",false,URL,true);
        var fallback=new ArchiveText.Track(".fr","fr",false,URL+"&stale",false);
        var auto=new ArchiveText.Track("a.ja","ja",true,URL,false);
        var english=new ArchiveText.Track(".en","en",false,URL,false);
        var ordered=TextArchive.prioritize(java.util.List.of(nativeTrack),
                java.util.List.of(english,fallback,auto),".en");
        assertEquals(java.util.List.of(english,nativeTrack,auto),ordered);
        assertEquals(java.util.List.of(nativeTrack,auto,english),
                TextArchive.prioritize(java.util.List.of(nativeTrack),ordered,""));
        var autoBn=new ArchiveText.Track("a.bn","bn",true,URL,false);
        var autoEn=new ArchiveText.Track("a.en","en",true,URL,false);
        assertEquals(java.util.List.of(autoEn,autoBn,english),
                TextArchive.prioritize(java.util.List.of(),java.util.List.of(english,autoBn,autoEn),""));
    }

    @Test public void protoPlayerDropsLocatorsAndCredentials() throws Exception {
        var player=app.morphe.extension.shared.innertube.PlayerResponseOuterClass.PlayerResponse.newBuilder()
                .setVideoDetails(app.morphe.extension.shared.innertube.PlayerResponseOuterClass.VideoDetails
                        .newBuilder().setVideoId(VIDEO).setTitle("Observed").setLengthSeconds(57))
                .setStreamingData(app.morphe.extension.shared.innertube.PlayerResponseOuterClass.StreamingData
                        .newBuilder().addAdaptiveFormats(app.morphe.extension.shared.innertube.PlayerResponseOuterClass.Format
                                .newBuilder().setItag(251).setUrl(URL).setSignatureCipher("SECRET"))).build();
        JSONObject metadata=PlayerObservation.metadata(player);
        assertEquals(57000,metadata.getLong("duration_ms"));
        assertEquals(251,metadata.getJSONArray("offered").getJSONObject(0).getInt("itag"));
        assertFalse(metadata.toString().contains("SECRET"));
    }

    @Test public void cumulativeAndReusedReadBuffersDoNotRepeatOrMutate() {
        var out=new java.io.ByteArrayOutputStream();
        var buffer=java.nio.ByteBuffer.allocateDirect(32);
        buffer.put((byte)1).put((byte)2);
        ArchiveText.append(out,buffer,0);
        buffer.put((byte)3);
        ArchiveText.append(out,buffer,2);
        assertEquals(3,buffer.position());
        assertEquals(32,buffer.limit());
        buffer.clear();
        buffer.put((byte)4);
        ArchiveText.append(out,buffer,0);
        assertArrayEquals(new byte[]{1,2,3,4},out.toByteArray());
    }
}
