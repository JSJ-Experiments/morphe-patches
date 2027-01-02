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

        // LockupViewModel (8179) title + ShelfHeaderModel (229393850) shelf title extraction
        var attrStr=new java.io.ByteArrayOutputStream();
        var ca=com.google.protobuf.CodedOutputStream.newInstance(attrStr);
        ca.writeString(1,"Lockup Card Title"); ca.flush();
        var lmvm=new java.io.ByteArrayOutputStream();
        var cb=com.google.protobuf.CodedOutputStream.newInstance(lmvm);
        cb.writeByteArray(1,attrStr.toByteArray()); cb.flush();
        var lmeta=new java.io.ByteArrayOutputStream();
        var cc=com.google.protobuf.CodedOutputStream.newInstance(lmeta);
        cc.writeByteArray(8178,lmvm.toByteArray()); cc.flush();
        var lvm=new java.io.ByteArrayOutputStream();
        var cd=com.google.protobuf.CodedOutputStream.newInstance(lvm);
        cd.writeString(2,"https://i.ytimg.com/vi/abcdefghijk/hq720.jpg?sqp=SECRET");
        cd.writeByteArray(3,lmeta.toByteArray());
        cd.writeString(4,"abcdefghijk"); cd.flush();
        var shData=new java.io.ByteArrayOutputStream();
        var ce=com.google.protobuf.CodedOutputStream.newInstance(shData);
        ce.writeString(20,"Listen again"); ce.flush();
        var shModel=new java.io.ByteArrayOutputStream();
        var cf=com.google.protobuf.CodedOutputStream.newInstance(shModel);
        cf.writeByteArray(1,shData.toByteArray()); cf.flush();
        var feed=new java.io.ByteArrayOutputStream();
        var cg=com.google.protobuf.CodedOutputStream.newInstance(feed);
        cg.writeByteArray(229393850,shModel.toByteArray());
        cg.writeByteArray(8179,lvm.toByteArray()); cg.flush();

        var rich=FeedObservation.readProtobuf(feed.toByteArray(),"browse",false,false);
        assertNotNull(rich);
        assertFalse(rich.toString().contains("SECRET"));
        assertEquals("Listen again",rich.getJSONArray("shelves").getString(0));
        assertEquals("Lockup Card Title",rich.getJSONArray("cards").getJSONObject(0).getString("title"));

        // Classic VideoWithContextModel (232954548) + Litho chip (2222) + CommentModel (203234692) gated on allowComments
        var vMeta=new java.io.ByteArrayOutputStream();
        var cw1=com.google.protobuf.CodedOutputStream.newInstance(vMeta);
        cw1.writeString(1,"Classic Feed Title"); cw1.flush();
        var vThumb=new java.io.ByteArrayOutputStream();
        var cw2=com.google.protobuf.CodedOutputStream.newInstance(vThumb);
        cw2.writeString(1,"https://i.ytimg.com/vi/classic1234/hqdefault.jpg?sqp=NOPE"); cw2.flush();
        var vData=new java.io.ByteArrayOutputStream();
        var c3=com.google.protobuf.CodedOutputStream.newInstance(vData);
        c3.writeByteArray(1,vThumb.toByteArray());
        c3.writeByteArray(2,vMeta.toByteArray()); c3.flush();
        var vwcData=new java.io.ByteArrayOutputStream();
        var c4=com.google.protobuf.CodedOutputStream.newInstance(vwcData);
        c4.writeByteArray(1,vData.toByteArray()); c4.flush();
        var vwcModel=new java.io.ByteArrayOutputStream();
        var c5=com.google.protobuf.CodedOutputStream.newInstance(vwcModel);
        c5.writeByteArray(18,vwcData.toByteArray()); c5.flush();

        var chipModel=new java.io.ByteArrayOutputStream();
        var c6=com.google.protobuf.CodedOutputStream.newInstance(chipModel);
        c6.writeString(1,"Latest"); c6.flush();
        var chipF7=new java.io.ByteArrayOutputStream();
        var c7=com.google.protobuf.CodedOutputStream.newInstance(chipF7);
        c7.writeByteArray(515398970,chipModel.toByteArray()); c7.flush();
        var chip=new java.io.ByteArrayOutputStream();
        var c8=com.google.protobuf.CodedOutputStream.newInstance(chip);
        c8.writeByteArray(7,chipF7.toByteArray()); c8.flush();

        var cBody=new java.io.ByteArrayOutputStream();
        var c9=com.google.protobuf.CodedOutputStream.newInstance(cBody);
        c9.writeString(1,"Great live version!"); c9.flush();
        var cProps=new java.io.ByteArrayOutputStream();
        var c10=com.google.protobuf.CodedOutputStream.newInstance(cProps);
        c10.writeString(1,"UgwProtoComment1");
        c10.writeByteArray(3,cBody.toByteArray()); c10.flush();
        var cData=new java.io.ByteArrayOutputStream();
        var c11=com.google.protobuf.CodedOutputStream.newInstance(cData);
        c11.writeByteArray(2,cProps.toByteArray()); c11.flush();
        var cModel=new java.io.ByteArrayOutputStream();
        var c12=com.google.protobuf.CodedOutputStream.newInstance(cModel);
        c12.writeByteArray(1,cData.toByteArray()); c12.flush();

        var combined=new java.io.ByteArrayOutputStream();
        var c13=com.google.protobuf.CodedOutputStream.newInstance(combined);
        c13.writeByteArray(232954548,vwcModel.toByteArray());
        c13.writeByteArray(2222,chip.toByteArray());
        c13.writeByteArray(203234692,cModel.toByteArray()); c13.flush();

        var noComments=FeedObservation.readProtobuf(combined.toByteArray(),"next",false,false);
        assertNotNull(noComments);
        assertFalse(noComments.has("comments"));
        assertEquals("Classic Feed Title",noComments.getJSONArray("cards").getJSONObject(0).getString("title"));
        assertEquals("Latest",noComments.getJSONArray("chips").getString(0));

        var withComments=FeedObservation.readProtobuf(combined.toByteArray(),"next",false,true);
        assertNotNull(withComments);
        assertEquals("Great live version!",withComments.getJSONArray("comments").getJSONObject(0).getString("text"));
        assertEquals("UgwProtoComment1",withComments.getJSONArray("comments").getJSONObject(0).getString("id"));

        // Native Mix / PlaylistPanelRenderer (50631000) extraction
        var panelProto=app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Panel.newBuilder()
                .setTitle("Mix - Hatsuboshi Gakuen")
                .setPlaylistId("RDmix12345678")
                .setSelectedIndex(0)
                .setVideoCount(25)
                .addItems(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Item.newBuilder()
                        .setVideo(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Video.newBuilder()
                                .setVideoId("mixvid00001")
                                .setSelected(true)
                                .setTitle(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Text.newBuilder()
                                        .setSimpleText("Metamorphose"))
                                .setShortBylineText(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Text.newBuilder()
                                        .setSimpleText("HATSUBOSHI GAKUEN"))
                                .setThumbnails(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Thumbnails.newBuilder()
                                        .addImages(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Thumbnail.newBuilder()
                                                .setUrl("https://i.ytimg.com/vi/mixvid00001/hqdefault.jpg?sqp=SECRET_MIX")))))
                .addItems(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Item.newBuilder()
                        .setVideo(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Video.newBuilder()
                                .setVideoId("mixvid00002")
                                .setTitle(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Text.newBuilder()
                                        .setSimpleText("1 2 Fanclub Cover"))
                                .setShortBylineText(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Text.newBuilder()
                                        .setSimpleText("Akashi Myu"))))
                .build();
        var mixWrap=new java.io.ByteArrayOutputStream();
        var cm=com.google.protobuf.CodedOutputStream.newInstance(mixWrap);
        cm.writeByteArray(50631000,panelProto.toByteArray()); cm.flush();
        var mixObs=FeedObservation.readProtobuf(mixWrap.toByteArray(),"next",false,false);
        assertNotNull(mixObs);
        assertFalse(mixObs.toString().contains("SECRET_MIX"));
        var pJson=mixObs.getJSONObject("panel");
        assertEquals("Mix - Hatsuboshi Gakuen",pJson.getString("title"));
        assertEquals("RDmix12345678",pJson.getString("playlist_id"));
        assertTrue(pJson.getBoolean("is_mix"));
        assertEquals("mixvid00001",pJson.getString("selected_video"));
        assertEquals(2,pJson.getJSONArray("items").length());
        assertEquals("Metamorphose",mixObs.getJSONArray("cards").getJSONObject(0).getString("title"));
        assertEquals("HATSUBOSHI GAKUEN",mixObs.getJSONArray("cards").getJSONObject(0).getString("author"));
        assertEquals("/vi/mixvid00001/hqdefault.jpg",mixObs.getJSONArray("cards").getJSONObject(0).getString("thumbnail"));

        // Direct PlaylistPanelRenderer bytes (from PlaylistController.patch_getPanel())
        var direct=FeedObservation.readPlaylistPanelBytes(panelProto.toByteArray(),"mixvid00001","RDmix12345678");
        assertNotNull(direct);
        assertEquals("Mix - Hatsuboshi Gakuen",direct.getString("title"));
        assertTrue(direct.getBoolean("is_mix"));
        assertEquals(2,direct.getJSONArray("items").length());
        assertEquals("Metamorphose",direct.getJSONArray("cards").getJSONObject(0).getString("title"));

        // Channel card (CompactChannelModel 463210517), WatchEndpoint (48687757) YTM/YT playlist page, and PollPostModel (33557531)
        var be=new java.io.ByteArrayOutputStream();
        var cbe=com.google.protobuf.CodedOutputStream.newInstance(be);
        cbe.writeString(2,"UC1234567890abcdefghij"); cbe.flush();
        var ic=new java.io.ByteArrayOutputStream();
        var cic=com.google.protobuf.CodedOutputStream.newInstance(ic);
        cic.writeByteArray(48687626,be.toByteArray()); cic.flush();
        var ich=new java.io.ByteArrayOutputStream();
        var cich=com.google.protobuf.CodedOutputStream.newInstance(ich);
        cich.writeByteArray(169495254,ic.toByteArray()); cich.flush();
        var ccd=new java.io.ByteArrayOutputStream();
        var cccd=com.google.protobuf.CodedOutputStream.newInstance(ccd);
        cccd.writeString(2,"Akashi Myu Channel");
        cccd.writeByteArray(5,ich.toByteArray());
        cccd.writeString(10,"@akashimyu"); cccd.flush();
        var ccm=new java.io.ByteArrayOutputStream();
        var cccm=com.google.protobuf.CodedOutputStream.newInstance(ccm);
        cccm.writeByteArray(1,ccd.toByteArray()); cccm.flush();

        var we1=new java.io.ByteArrayOutputStream();
        var cwe1=com.google.protobuf.CodedOutputStream.newInstance(we1);
        cwe1.writeString(1,"ytmSong0001"); cwe1.writeString(2,"PLprivateUserList123"); cwe1.writeUInt32(3,0); cwe1.flush();
        var we2=new java.io.ByteArrayOutputStream();
        var cwe2=com.google.protobuf.CodedOutputStream.newInstance(we2);
        cwe2.writeString(1,"ytmSong0002"); cwe2.writeString(2,"PLprivateUserList123"); cwe2.writeUInt32(3,1); cwe2.flush();

        var pAuth=new java.io.ByteArrayOutputStream();
        var cpa=com.google.protobuf.CodedOutputStream.newInstance(pAuth);
        cpa.writeString(1,"Akashi Myu Channel"); cpa.writeByteArray(3,ich.toByteArray()); cpa.flush();
        var pHead=new java.io.ByteArrayOutputStream();
        var cph=com.google.protobuf.CodedOutputStream.newInstance(pHead);
        cph.writeByteArray(2,pAuth.toByteArray()); cph.flush();
        var pTxtAttr=new java.io.ByteArrayOutputStream();
        var cpta=com.google.protobuf.CodedOutputStream.newInstance(pTxtAttr);
        cpta.writeString(1,"Which cover next?"); cpta.flush();
        var pTxt=new java.io.ByteArrayOutputStream();
        var cpt=com.google.protobuf.CodedOutputStream.newInstance(pTxt);
        cpt.writeByteArray(1,pTxtAttr.toByteArray()); cpt.flush();
        var pObj=new java.io.ByteArrayOutputStream();
        var cpo=com.google.protobuf.CodedOutputStream.newInstance(pObj);
        cpo.writeByteArray(3,pHead.toByteArray()); cpo.writeByteArray(4,pTxt.toByteArray()); cpo.flush();
        var pOpt=new java.io.ByteArrayOutputStream();
        var cpopt=com.google.protobuf.CodedOutputStream.newInstance(pOpt);
        cpopt.writeString(1,"Acoustic"); cpopt.flush();
        var pOptH=new java.io.ByteArrayOutputStream();
        var cpoh=com.google.protobuf.CodedOutputStream.newInstance(pOptH);
        cpoh.writeByteArray(1767,pOpt.toByteArray()); cpoh.flush();
        var pOpts=new java.io.ByteArrayOutputStream();
        var cpos=com.google.protobuf.CodedOutputStream.newInstance(pOpts);
        cpos.writeByteArray(1,pOptH.toByteArray()); cpos.flush();
        var pAtt=new java.io.ByteArrayOutputStream();
        var cpatt=com.google.protobuf.CodedOutputStream.newInstance(pAtt);
        cpatt.writeByteArray(1768,pOpts.toByteArray()); cpatt.flush();
        var pData=new java.io.ByteArrayOutputStream();
        var cpd=com.google.protobuf.CodedOutputStream.newInstance(pData);
        cpd.writeByteArray(1,pObj.toByteArray()); cpd.writeByteArray(6,pAtt.toByteArray()); cpd.flush();
        var pollM=new java.io.ByteArrayOutputStream();
        var cpm=com.google.protobuf.CodedOutputStream.newInstance(pollM);
        cpm.writeByteArray(1,pData.toByteArray()); cpm.flush();

        var page=new java.io.ByteArrayOutputStream();
        var cp=com.google.protobuf.CodedOutputStream.newInstance(page);
        cp.writeByteArray(463210517,ccm.toByteArray());
        cp.writeByteArray(48687757,we1.toByteArray());
        cp.writeByteArray(48687757,we2.toByteArray());
        cp.writeByteArray(33557531,pollM.toByteArray()); cp.flush();

        var pageObs=FeedObservation.readProtobuf(page.toByteArray(),"browse",false,false);
        assertNotNull(pageObs);
        assertEquals("UC1234567890abcdefghij",pageObs.getJSONArray("channels").getJSONObject(0).getString("id"));
        assertEquals("@akashimyu",pageObs.getJSONArray("channels").getJSONObject(0).getString("handle"));
        var pl0=pageObs.getJSONArray("playlists").getJSONObject(0);
        assertEquals("PLprivateUserList123",pl0.getString("playlist_id"));
        assertEquals(2,pl0.getInt("item_count"));
        assertEquals("ytmSong0001",pl0.getJSONArray("items").getJSONObject(0).getString("id"));
        var post0=pageObs.getJSONArray("posts").getJSONObject(0);
        assertEquals("Which cover next?",post0.getString("text"));
        assertEquals("Acoustic",post0.getJSONArray("poll_options").getString(0));
    }
}
