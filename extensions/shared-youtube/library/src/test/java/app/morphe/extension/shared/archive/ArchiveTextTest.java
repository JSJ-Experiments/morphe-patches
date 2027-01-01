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
        JSONObject d=new JSONObject().put("videoId",VIDEO).put("title","Title").put("visitorData","SECRET")
                .put("viewCount","910").put("shortDescription","desc "+URL);
        var fields=ArchiveText.metadata(new JSONObject().put("videoDetails",d),VIDEO);
        assertFalse(fields.toString().contains("SECRET"));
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
}
