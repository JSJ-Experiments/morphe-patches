package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class FeedObservationTest {
    @Test public void boundedAndNotAnImpression() throws Exception {
        var card=new JSONObject("""
            {"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Test"},
              "thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/vi/abcdefghijk/hq.jpg?sig=SECRET"}]},
              "visitorData":"SECRET","trackingParams":"SECRET"}}
            """);
        var cards=new JSONArray();
        for (int i=0;i<150;i++) cards.put(card);
        var root=new JSONObject().put("shelfRenderer",new JSONObject().put("title","Previous plays").put("contents",cards))
                .put("searchSuggestionRenderer",new JSONObject().put("suggestion","SECRET"));
        var result=FeedObservation.read(root,"browse",false,false);
        assertFalse(result.toString().contains("SECRET"));
        assertEquals("fetched",result.getString("evidence"));
        assertEquals(80,result.getJSONArray("items").length());
        var last=result.getJSONArray("cards").getJSONObject(79);
        assertEquals(80,last.getInt("rank"));
        assertEquals(0,last.getInt("shelf"));
        assertEquals("/vi/abcdefghijk/hq.jpg",last.getString("thumbnail"));
    }

    @Test public void privateInputsAreIndependent() throws Exception {
        var root=new JSONObject("""
            {"commentThreadRenderer":{
              "comment":{"commentRenderer":{"commentId":"p","contentText":"parent","pinnedCommentBadge":{}}},
              "replies":{"commentRenderer":{"commentId":"r","contentText":"reply","authorIsChannelOwner":true}}
            }}
            """);
        assertNull(FeedObservation.read(root,"next",true,false));
        assertNull(FeedObservation.read(root,"search",false,true));
        var comments=FeedObservation.read(root,"next",false,true).getJSONArray("comments");
        for (int i=0;i<2;i++) {
            var c=comments.getJSONObject(i);
            if ("r".equals(c.getString("id"))) {
                assertEquals("p",c.getString("parent"));
                assertTrue(c.getBoolean("creator"));
                assertFalse(c.has("pinned"));
            } else {
                assertTrue(c.getBoolean("pinned"));
                assertFalse(c.has("creator"));
            }
        }
        var suggestions=new JSONArray().put("pre").put(new JSONArray().put("prefix"));
        assertNull(FeedObservation.read(suggestions,"complete/search",false,true));
        assertEquals("prefix",FeedObservation.read(suggestions,"complete/search",true,false)
                .getJSONArray("predictions").getString(0));
    }

    @Test public void playlistResultsNeedSuccessAndExactVideo() throws Exception {
        String result="""
            {"status":"STATUS_SUCCEEDED","playlistEditResults":[
              {"playlistEditVideoAddedResultData":{"videoId":"abcdefghijk","setVideoId":"SECRET"}}]}
            """;
        assertEquals(java.util.Set.of("abcdefghijk"),FeedObservation.addedVideos(result.getBytes()));
        assertTrue(FeedObservation.addedVideos(result.replace("SUCCEEDED","FAILED").getBytes()).isEmpty());
    }

    @Test public void incompleteDetailsDoNotClaimDeletionOrInventCounts() throws Exception {
        var status=new JSONObject().put("status","LOGIN_REQUIRED");
        var data=new JSONObject().put("playabilityStatus",status);
        assertFalse(ArchiveText.metadata(data,"v").has("availability"));
        status.put("reason","This video is private.");
        assertEquals("private",ArchiveText.metadata(data,"v").getString("availability"));
        data.put("videoDetails",new JSONObject().put("videoId","v").put("shortDescription","#旅行 #trip").put("likeCount",0));
        var info=ArchiveText.metadata(data,"v");
        assertEquals(0,info.getInt("likeCount"));
        assertFalse(info.has("commentCount"));
        assertEquals("#旅行",info.getJSONArray("hashtags").getString(0));
    }

    @Test public void storyboardValidationBounds() {
        byte[] jpeg=new byte[]{(byte)0xff,(byte)0xd8,1,2,(byte)0xff,(byte)0xd9};
        assertTrue(StoryboardArchive.valid(1,0,160,90,40,5,5,2000,80000,jpeg));
        assertFalse(StoryboardArchive.valid(1,2,160,90,40,5,5,2000,80000,jpeg)); // sheet 2 starts at frame 50 >= 40
        assertFalse(StoryboardArchive.valid(32,0,160,90,40,5,5,2000,80000,jpeg));
        assertFalse(StoryboardArchive.valid(1,0,160,90,40,5,5,0,0,jpeg));
        assertFalse(StoryboardArchive.valid(1,0,160,90,40,5,5,2000,80000,new byte[]{1,2,3,4}));
        assertFalse(StoryboardArchive.valid(1,0,160,90,40,5,5,2000,80000,null));
    }

    @Test public void chaptersAndFeedbackResponsesAreExtractedCleanly() throws Exception {
        var data=new JSONObject().put("videoDetails",new JSONObject().put("videoId","abcdefghijk")
                .put("shortDescription","0:00 Intro\n1:23 Verse\n1:02:03 Outro\nhttps://secret.example/x"));
        var info=ArchiveText.metadata(data,"abcdefghijk");
        var chapters=info.getJSONArray("chapters");
        assertEquals(3,chapters.length());
        assertEquals(0L,chapters.getJSONObject(0).getLong("start_ms"));
        assertEquals("Intro",chapters.getJSONObject(0).getString("title"));
        assertEquals(83000L,chapters.getJSONObject(1).getLong("start_ms"));
        assertEquals(3723000L,chapters.getJSONObject(2).getLong("start_ms"));

        var fb=new JSONObject("""
            {"feedbackResponses":[{"isProcessed":true}],
             "actions":[{"addToToastAction":{"item":{"notificationTextRenderer":{
               "successResponseText":{"simpleText":"Video removed from Watch history"}}}}}]}
            """);
        var obs=FeedObservation.read(fb,"feedback",false,false);
        assertEquals(1,obs.getInt("processed"));
        assertEquals("Video removed from Watch history",obs.getJSONArray("notices").getJSONObject(0).getString("label"));
    }

    @Test public void protobufFeedScanExtractsPublicCardsWithoutLeakingSecrets() throws Exception {
        var inner=new java.io.ByteArrayOutputStream();
        var c1=com.google.protobuf.CodedOutputStream.newInstance(inner);
        c1.writeString(1,"https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg?sqp=SECRET&rs=TOKEN");
        c1.writeString(2,"visitorData=SECRET");
        c1.writeString(3,"https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg?sqp=DUP");
        c1.writeString(4,"https://i.ytimg.com/vi_webp/1234567890_/sddefault.webp?sig=SECRET");
        c1.writeString(5,"https://evil.example/vi/zzzzzzzzzzz/hq.jpg");
        c1.flush();
        var outer=new java.io.ByteArrayOutputStream();
        var c2=com.google.protobuf.CodedOutputStream.newInstance(outer);
        c2.writeByteArray(9,inner.toByteArray());
        c2.flush();
        byte[] wire=outer.toByteArray();

        assertNull(FeedObservation.readProtobuf(wire,"search",false));
        var obs=FeedObservation.readProtobuf(wire,"browse",false);
        assertNotNull(obs);
        assertEquals("protobuf",obs.getString("format"));
        assertEquals("fetched",obs.getString("evidence"));
        assertFalse(obs.toString().contains("SECRET"));
        assertFalse(obs.toString().contains("TOKEN"));
        assertEquals(2,obs.getJSONArray("items").length());
        assertEquals("abcdefghijk",obs.getJSONArray("items").getString(0));
        assertEquals("1234567890_",obs.getJSONArray("items").getString(1));
        assertEquals("/vi/abcdefghijk/hqdefault.jpg",obs.getJSONArray("cards").getJSONObject(0).getString("thumbnail"));
        assertEquals("/vi_webp/1234567890_/sddefault.webp",obs.getJSONArray("cards").getJSONObject(1).getString("thumbnail"));
    }
}
