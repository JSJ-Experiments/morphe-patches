package app.morphe.extension.shared.archive;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Allowlisted display data only. Fetched cards are not visibility or click evidence. */
final class FeedObservation {
    private final JSONArray items=new JSONArray(), cards=new JSONArray(), shelves=new JSONArray(),
            chips=new JSONArray(), comments=new JSONArray(), predictions=new JSONArray(), notices=new JSONArray();
    private int remaining=12000, characters=16000;
    private final boolean allowSearch, allowComments;

    private FeedObservation(boolean search,boolean comments) {
        this.allowSearch=search;
        this.allowComments=comments;
    }

    static boolean privateSearch(String endpoint) {
        return switch (endpoint) {
            case "search","music/get_search_suggestions","complete/search" -> true;
            default -> false;
        };
    }

    /** Only explicit successful additions, never a request or picker impression. */
    static java.util.Set<String> addedVideos(byte[] raw) throws Exception {
        var ids=new java.util.LinkedHashSet<String>();
        if (raw[0]=='{') {
            JSONObject o=new JSONObject(new String(raw,java.nio.charset.StandardCharsets.UTF_8));
            JSONArray results=o.optJSONArray("playlistEditResults");
            if (!"STATUS_SUCCEEDED".equals(o.optString("status")) || results==null) return ids;
            for (int i=0;i<Math.min(results.length(),200);i++) {
                JSONObject item=results.optJSONObject(i);
                var entry=item==null?null:item.optJSONObject("playlistEditVideoAddedResultData");
                if (entry!=null && entry.optString("videoId","").matches("[a-zA-Z0-9_-]{11}"))
                    ids.add(entry.getString("videoId"));
            }
        } else {
            var response=app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer
                    .QueueSaveEditResponse.parseFrom(raw);
            if (response.getStatus()==1) {
                for (int i=0;i<Math.min(200,response.getResultsCount());i++) {
                    String video=response.getResults(i).getAddedEntry().getVideoId();
                    if (video.matches("[a-zA-Z0-9_-]{11}")) ids.add(video);
                }
            }
        }
        return ids;
    }

    static JSONObject read(Object root,String endpoint,boolean search,boolean comments) throws Exception {
        if (!search && privateSearch(endpoint)) return null;
        FeedObservation capture=new FeedObservation(search,comments);
        JSONObject out=new JSONObject().put("source",endpoint).put("evidence","fetched");
        if (root instanceof JSONArray a && "complete/search".equals(endpoint)) {
            if (a.opt(0) instanceof String query) out.put("prefix",ArchiveText.clean(query,128));
            JSONArray choices=a.optJSONArray(1);
            if (choices!=null) for (int i=0;i<Math.min(choices.length(),12);i++) {
                Object value=choices.opt(i);
                if (value instanceof JSONArray row) value=row.opt(0);
                if (value instanceof String text) capture.predictions.put(ArchiveText.clean(text,128));
            }
        } else {
            if (search && privateSearch(endpoint) && root instanceof JSONObject o && o.opt("query") instanceof String q)
                out.put("query",ArchiveText.clean(q,192));
            if ("feedback".equals(endpoint) && root instanceof JSONObject o) {
                var responses=o.optJSONArray("feedbackResponses");
                if (responses!=null && responses.length()>0) {
                    int ok=0;
                    for (int i=0;i<Math.min(responses.length(),32);i++) {
                        var r=responses.optJSONObject(i);
                        if (r!=null && r.optBoolean("isProcessed")) ok++;
                    }
                    if (ok>0) out.put("processed",ok);
                }
            }
            capture.walk(root,0,-1,null,false);
        }
        if (capture.items.length()>0) out.put("items",capture.items).put("cards",capture.cards);
        if (capture.shelves.length()>0) out.put("shelves",capture.shelves);
        if (capture.chips.length()>0) out.put("chips",capture.chips);
        if (capture.comments.length()>0) out.put("comments",capture.comments);
        if (capture.predictions.length()>0) out.put("predictions",capture.predictions);
        if (capture.notices.length()>0) out.put("notices",capture.notices);
        return out.length()==2?null:out;
    }

    private static final Pattern PUBLIC_THUMB=Pattern.compile(
            "^https://i\\.ytimg\\.com(/vi(?:_webp)?/([A-Za-z0-9_-]{11})/[A-Za-z0-9_-]+\\.(?:jpg|webp))(?:\\?.*)?$");
    private static final byte[] THUMB_PREFIX="https://i.ytimg.com/vi".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern VIDEO_ID_RE=Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern PLAYLIST_ID_RE=Pattern.compile("[A-Za-z0-9_-]{2,128}");
    private static final Pattern CHANNEL_ID_RE=Pattern.compile("UC[A-Za-z0-9_-]{18,32}");
    private static final Pattern HANDLE_RE=Pattern.compile("@[\\p{L}\\p{N}_.-]{1,100}");
    private static final Pattern COMMENT_ID_RE=Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    private static final int MAX_PROTO_CARDS=120;

    private static final class ChannelInfo {
        final String id;
        String name="";
        String handle="";
        String subscribers="";
        String videoCount="";
        String monthlyAudience="";
        String badge="";
        Boolean subscribed;
        int bellState=-1;
        ChannelInfo(String id) { this.id=id; }
    }

    private static final class ProtoState {
        final String endpoint;
        final boolean allowComments;
        final LinkedHashMap<String,String> thumbs=new LinkedHashMap<>();
        final LinkedHashMap<String,String> cardTitles=new LinkedHashMap<>();
        final LinkedHashMap<String,String> cardAuthors=new LinkedHashMap<>();
        final LinkedHashMap<String,String> cardSubtitles=new LinkedHashMap<>();
        final LinkedHashMap<String,String> cardDurations=new LinkedHashMap<>();
        final LinkedHashMap<String,Integer> cardProgress=new LinkedHashMap<>();
        final java.util.LinkedHashSet<String> shelves=new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> chips=new java.util.LinkedHashSet<>();
        final JSONArray comments=new JSONArray();
        final LinkedHashMap<String,ChannelInfo> channels=new LinkedHashMap<>();
        final LinkedHashMap<String,LinkedHashMap<String,Integer>> playlistTracks=new LinkedHashMap<>();
        final LinkedHashMap<String,String> playlistTitles=new LinkedHashMap<>();
        final java.util.LinkedHashSet<String> playlistLinks=new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> playlistLabels=new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> infoCards=new java.util.LinkedHashSet<>();
        final JSONArray posts=new JSONArray();
        final java.util.HashSet<String> postKeys=new java.util.HashSet<>();
        String pageTitle="", pageDescription="", pageMetadata="", commentCount="";
        long estimatedResults=-1;
        String entityVideoId="", likeStatus="";
        long exactLikeCount=-1;
        JSONObject heatmap;
        JSONArray chapters;
        final LinkedHashMap<String,Integer> markerCounts=new LinkedHashMap<>();
        JSONObject panel;
        int budget=22000;

        ProtoState(String endpoint,boolean allowComments) {
            this.endpoint=endpoint==null?"":endpoint;
            this.allowComments=allowComments;
        }

        void putThumb(String vid,String thumbPath) {
            if (thumbs.size()>=MAX_PROTO_CARDS && !thumbs.containsKey(vid)) return;
            String prev=thumbs.get(vid);
            if (prev==null || (prev.isEmpty() && !thumbPath.isEmpty())) thumbs.put(vid,thumbPath);
        }

        void putTitle(String vid,String title) {
            if (!vid.isEmpty() && !title.isEmpty() && cardTitles.size()<MAX_PROTO_CARDS) cardTitles.putIfAbsent(vid,title);
        }

        void putAuthor(String vid,String author) {
            if (!vid.isEmpty() && !author.isEmpty() && cardAuthors.size()<MAX_PROTO_CARDS) cardAuthors.putIfAbsent(vid,author);
        }

        void putSubtitle(String vid,String sub) {
            if (!vid.isEmpty() && !sub.isEmpty() && cardSubtitles.size()<MAX_PROTO_CARDS) cardSubtitles.putIfAbsent(vid,sub);
        }

        void putDuration(String vid,String dur) {
            if (!vid.isEmpty() && !dur.isEmpty() && cardDurations.size()<MAX_PROTO_CARDS) cardDurations.putIfAbsent(vid,dur);
        }

        void putProgress(String vid,int pct) {
            if (!vid.isEmpty() && pct>0 && pct<=100 && cardProgress.size()<MAX_PROTO_CARDS) cardProgress.putIfAbsent(vid,pct);
        }

        ChannelInfo putChannel(String cid,String name,String handle) {
            if (cid.isEmpty() || (channels.size()>=32 && !channels.containsKey(cid))) return null;
            ChannelInfo info=channels.get(cid);
            if (info==null) {
                info=new ChannelInfo(cid);
                channels.put(cid,info);
            }
            if (info.name.isEmpty() && !name.isEmpty()) info.name=name;
            if (info.handle.isEmpty() && !handle.isEmpty()) info.handle=handle;
            return info;
        }

        void putPlaylistTrack(String pid,String vid,int index) {
            if (pid.isEmpty() || vid.isEmpty()) return;
            if (!playlistTracks.containsKey(pid) && playlistTracks.size()>=8) return;
            var map=playlistTracks.computeIfAbsent(pid,k->new LinkedHashMap<>());
            if (map.size()<MAX_PROTO_CARDS) map.putIfAbsent(vid,index);
            // Also register the video so YTM official songs (lh3.googleusercontent.com art) appear in cards!
            putThumb(vid,"");
        }
    }

    static boolean isMixPlaylistId(String pid) {
        return pid!=null && (pid.startsWith("RD") || pid.startsWith("VLRD"));
    }

    static boolean isGeneratedPlaylistId(String pid) {
        return pid!=null && (pid.startsWith("RD") || pid.startsWith("OLAK5uy_") || pid.equals("LM")
                || pid.equals("LL") || pid.equals("WL") || pid.startsWith("MPREb_"));
    }

    /**
     * Strictly allowlisted protobuf wire scan for native Android InnerTube responses.
     * Extracts:
     *  - Canonical public i.ytimg.com video thumbnails (query stripped) & 11-char video IDs.
     *  - Card titles, subtitles (channel/views/age), authors & durations from LockupViewModel (8179),
     *    VideoWithContextModel (232954548), GridVideoModel (234662488), CompactVideoModel (232971250),
     *    and ShortsLockupViewModel (518308277).
     *  - PlaylistPanelRenderer (50631000) Mix / playlist panels & WatchEndpoint (48687757) playlist pages
     *    across YT and YTM (private, public, generated Mixes, Albums, Watch Later, Liked Music, user-named).
     *  - Channel cards & links (CompactChannelModel 463210517, BrowseEndpoint 48687626, CompactPlaylistModel 202672916).
     *  - Shelf headers, Litho filter chips, community posts/polls, and comments (gated by allowComments).
     * Never retains tokens, visitorData, trackingParams, or signed URLs.
     */
    static JSONObject readProtobuf(byte[] raw,String endpoint,boolean search,boolean allowComments) throws Exception {
        if (raw==null || raw.length==0 || (!search && privateSearch(endpoint))) return null;
        ProtoState st=new ProtoState(endpoint,allowComments);
        scanProto(raw,0,raw.length,0,st);
        boolean hasEntities=!st.entityVideoId.isEmpty() && (st.exactLikeCount>=0 || !st.likeStatus.isEmpty()
                || st.heatmap!=null || (st.chapters!=null && st.chapters.length()>0)
                || !st.commentCount.isEmpty() || !st.markerCounts.isEmpty());
        if (st.thumbs.isEmpty() && st.shelves.isEmpty() && st.chips.isEmpty() && st.comments.length()==0
                && st.panel==null && st.channels.isEmpty() && st.playlistTracks.isEmpty()
                && st.posts.length()==0 && st.playlistLabels.isEmpty() && st.pageTitle.isEmpty()
                && !hasEntities && st.estimatedResults<0 && st.infoCards.isEmpty()) return null;
        JSONObject out=new JSONObject().put("source",endpoint).put("evidence","fetched").put("format","protobuf");
        if (!st.pageTitle.isEmpty()) out.put("page_title",st.pageTitle);
        if (!st.pageDescription.isEmpty()) out.put("page_description",st.pageDescription);
        if (!st.pageMetadata.isEmpty()) out.put("page_metadata",st.pageMetadata);
        if (st.estimatedResults>=0) out.put("estimated_results",st.estimatedResults);
        if (!st.thumbs.isEmpty()) {
            JSONArray items=new JSONArray(), cards=new JSONArray();
            int rank=0;
            for (var e:st.thumbs.entrySet()) {
                rank++;
                String vid=e.getKey();
                items.put(vid);
                JSONObject c=new JSONObject().put("id",vid).put("rank",rank);
                if (!e.getValue().isEmpty()) c.put("thumbnail",e.getValue());
                String title=st.cardTitles.get(vid);
                if (title!=null && !title.isEmpty()) c.put("title",title);
                String author=st.cardAuthors.get(vid);
                if (author!=null && !author.isEmpty()) c.put("author",author);
                String sub=st.cardSubtitles.get(vid);
                if (sub!=null && !sub.isEmpty()) c.put("subtitle",sub);
                String dur=st.cardDurations.get(vid);
                if (dur!=null && !dur.isEmpty()) c.put("duration",dur);
                Integer prog=st.cardProgress.get(vid);
                if (prog!=null && prog>0) c.put("watched_pct",prog);
                cards.put(c);
            }
            out.put("items",items).put("cards",cards);
        }
        if (st.panel!=null) out.put("panel",st.panel);
        if (!st.playlistTracks.isEmpty()) {
            // Find primary playlist for page header attribution (largest tracklist on browse pages).
            String primaryPid="";
            int bestCount=0;
            for (var entry:st.playlistTracks.entrySet()) {
                if (entry.getValue().size()>bestCount) {
                    bestCount=entry.getValue().size();
                    primaryPid=entry.getKey();
                }
            }
            JSONArray pls=new JSONArray();
            for (var entry:st.playlistTracks.entrySet()) {
                String pid=entry.getKey();
                var tracks=entry.getValue();
                if (tracks.isEmpty()) continue;
                JSONArray tArr=new JSONArray();
                for (var tr:tracks.entrySet()) {
                    String vid=tr.getKey();
                    JSONObject item=new JSONObject().put("id",vid);
                    if (tr.getValue()>=0) item.put("index",tr.getValue());
                    String title=st.cardTitles.get(vid);
                    if (title!=null && !title.isEmpty()) item.put("title",title);
                    String author=st.cardAuthors.get(vid);
                    if (author!=null && !author.isEmpty()) item.put("author",author);
                    String sub=st.cardSubtitles.get(vid);
                    if (sub!=null && !sub.isEmpty()) item.put("subtitle",sub);
                    String thumb=st.thumbs.get(vid);
                    if (thumb!=null && !thumb.isEmpty()) item.put("thumbnail",thumb);
                    tArr.put(item);
                }
                JSONObject pl=new JSONObject()
                        .put("playlist_id",pid)
                        .put("is_mix",isMixPlaylistId(pid))
                        .put("is_generated",isGeneratedPlaylistId(pid))
                        .put("items",tArr)
                        .put("item_count",tArr.length());
                String pTitle=st.playlistTitles.getOrDefault(pid,"");
                if (pTitle.isEmpty() && st.panel!=null && pid.equals(st.panel.optString("playlist_id","")))
                    pTitle=st.panel.optString("title","");
                if (pTitle.isEmpty() && pid.equals(primaryPid) && !st.pageTitle.isEmpty()
                        && ("browse".equals(endpoint) || "get_queue".equals(endpoint) || "music/get_queue".equals(endpoint)))
                    pTitle=st.pageTitle;
                if (!pTitle.isEmpty()) pl.put("title",pTitle);
                if (pid.equals(primaryPid) && "browse".equals(endpoint)) {
                    if (!st.pageDescription.isEmpty()) pl.put("description",st.pageDescription);
                    if (!st.pageMetadata.isEmpty()) pl.put("meta_summary",st.pageMetadata);
                }
                pls.put(pl);
            }
            if (pls.length()>0) out.put("playlists",pls);
        }
        if (!st.channels.isEmpty()) {
            JSONArray chArr=new JSONArray();
            for (ChannelInfo ch:st.channels.values()) {
                JSONObject c=new JSONObject().put("id",ch.id);
                if (!ch.name.isEmpty()) c.put("name",ch.name);
                if (!ch.handle.isEmpty()) c.put("handle",ch.handle);
                if (!ch.subscribers.isEmpty()) c.put("subscribers",ch.subscribers);
                if (!ch.videoCount.isEmpty()) c.put("video_count",ch.videoCount);
                if (!ch.monthlyAudience.isEmpty()) c.put("monthly_audience",ch.monthlyAudience);
                if (!ch.badge.isEmpty()) c.put("badge",ch.badge);
                if (ch.subscribed!=null) c.put("subscribed",ch.subscribed);
                if (ch.bellState>=0) c.put("bell_state",ch.bellState);
                chArr.put(c);
            }
            out.put("channels",chArr);
        }
        if (!st.playlistLinks.isEmpty()) {
            JSONArray plLinks=new JSONArray();
            for (String p:st.playlistLinks) plLinks.put(p);
            out.put("playlist_links",plLinks);
        }
        if (!st.playlistLabels.isEmpty()) {
            JSONArray plLabels=new JSONArray();
            for (String l:st.playlistLabels) plLabels.put(l);
            out.put("playlist_labels",plLabels);
        }
        if (!st.infoCards.isEmpty()) {
            JSONArray ic=new JSONArray();
            for (String card:st.infoCards) ic.put(card);
            out.put("info_cards",ic);
        }
        if (st.posts.length()>0) out.put("posts",st.posts);
        if (!st.shelves.isEmpty()) {
            JSONArray sArr=new JSONArray();
            for (String s:st.shelves) sArr.put(s);
            out.put("shelves",sArr);
        }
        if (!st.chips.isEmpty()) {
            JSONArray cArr=new JSONArray();
            for (String ch:st.chips) cArr.put(ch);
            out.put("chips",cArr);
        }
        if (st.comments.length()>0) out.put("comments",st.comments);
        if (hasEntities) {
            JSONObject ent=new JSONObject().put("video_id",st.entityVideoId);
            if (st.exactLikeCount>=0) ent.put("like_count",st.exactLikeCount);
            if (!st.likeStatus.isEmpty()) ent.put("like_status",st.likeStatus);
            if (!st.commentCount.isEmpty()) ent.put("comment_count",st.commentCount);
            if (st.heatmap!=null) ent.put("heatmap",st.heatmap);
            if (st.chapters!=null && st.chapters.length()>0) ent.put("chapters",st.chapters);
            if (!st.markerCounts.isEmpty()) {
                JSONObject mc=new JSONObject();
                for (var e:st.markerCounts.entrySet()) mc.put(e.getKey(),e.getValue());
                ent.put("marker_counts",mc);
            }
            out.put("entities",ent);
        }
        return out;
    }

    static JSONObject readProtobuf(byte[] raw,String endpoint,boolean search) throws Exception {
        return readProtobuf(raw,endpoint,search,false);
    }

    private static boolean hasPrefix(byte[] raw,int off,int len) {
        if (len<THUMB_PREFIX.length) return false;
        for (int i=0;i<THUMB_PREFIX.length;i++) if (raw[off+i]!=THUMB_PREFIX[i]) return false;
        return true;
    }

    private static String readProtoStringField(byte[] raw,int off,int len,int targetField,int maxLen) {
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==targetField && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<=0 || size>maxLen*4 || size>len-in.getTotalBytesRead()) return "";
                    int pos=off+in.getTotalBytesRead();
                    return ArchiveText.clean(new String(raw,pos,size,StandardCharsets.UTF_8),maxLen);
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return "";
    }

    private static String readStringOrAttributed(byte[] raw,int off,int len,int maxLen) {
        if (len<=0) return "";
        String nested=readProtoStringField(raw,off,len,1,maxLen);
        if (!nested.isEmpty()) return nested;
        if (len<=maxLen*4 && looksPrintableUtf8(raw,off,len)) {
            return ArchiveText.clean(new String(raw,off,len,StandardCharsets.UTF_8),maxLen);
        }
        return "";
    }

    private static boolean looksPrintableUtf8(byte[] raw,int off,int len) {
        for (int i=0;i<len;i++) {
            int b=raw[off+i]&0xff;
            if (b<0x20 && b!='\n' && b!='\r' && b!='\t') return false;
        }
        return true;
    }

    private static String findFirstThumbVideoId(byte[] raw,int off,int len,int depth) {
        if (depth>8 || len<=0) return "";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (size>=THUMB_PREFIX.length && size<=512 && hasPrefix(raw,pos,size)) {
                        Matcher m=PUBLIC_THUMB.matcher(new String(raw,pos,size,StandardCharsets.UTF_8));
                        if (m.matches()) return m.group(2);
                    } else if (size>=4 && size<=65536) {
                        String nested=findFirstThumbVideoId(raw,pos,size,depth+1);
                        if (!nested.isEmpty()) return nested;
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return "";
    }

    private static void readShelfHeader(byte[] raw,int off,int len,int nestedField,java.util.LinkedHashSet<String> shelves) {
        if (shelves.size()>=24) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==nestedField && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<=0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    String title=readProtoStringField(raw,pos,size,20,128);
                    if (!title.isEmpty()) shelves.add(title);
                    break;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readLithoChip(byte[] raw,int off,int len,java.util.LinkedHashSet<String> chips) {
        if (chips.size()>=24) return;
        // Verified in LayoutComponentsFilter: chip (2222) -> field 7 -> model 515398970 -> label field 1
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==7 && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<=0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    CodedInputStream mIn=CodedInputStream.newInstance(raw,pos,size);
                    while (!mIn.isAtEnd()) {
                        int mt=mIn.readTag();
                        if (mt==0) break;
                        if (WireFormat.getTagFieldNumber(mt)==515398970 && WireFormat.getTagWireType(mt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int ms=mIn.readRawVarint32();
                            if (ms>0 && ms<=size-mIn.getTotalBytesRead()) {
                                String label=readProtoStringField(raw,pos+mIn.getTotalBytesRead(),ms,1,64);
                                if (!label.isEmpty()) chips.add(label);
                            }
                            return;
                        }
                        if (!mIn.skipField(mt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readCommentModel(byte[] raw,int off,int len,JSONArray comments) {
        if (comments.length()>=32) return;
        // Verified in element_texts.proto: CommentModel (203234692) -> CommentData (1) -> CommentProperties (2) -> id (1) & content (3 -> 1)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int dSize=in.readRawVarint32();
                    if (dSize<=0 || dSize>len-in.getTotalBytesRead()) return;
                    int dPos=off+in.getTotalBytesRead();
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,dPos,dSize);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        if (WireFormat.getTagFieldNumber(dt)==2 && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int pSize=dIn.readRawVarint32();
                            if (pSize<=0 || pSize>dSize-dIn.getTotalBytesRead()) return;
                            int pPos=dPos+dIn.getTotalBytesRead();
                            String cid="", body="";
                            CodedInputStream pIn=CodedInputStream.newInstance(raw,pPos,pSize);
                            while (!pIn.isAtEnd()) {
                                int pt=pIn.readTag();
                                if (pt==0) break;
                                int pf=WireFormat.getTagFieldNumber(pt), pw=WireFormat.getTagWireType(pt);
                                if (pw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int s=pIn.readRawVarint32();
                                    if (s<0 || s>pSize-pIn.getTotalBytesRead()) break;
                                    int sp=pPos+pIn.getTotalBytesRead();
                                    pIn.skipRawBytes(s);
                                    if (pf==1 && s>0 && s<=128) {
                                        String cand=new String(raw,sp,s,StandardCharsets.US_ASCII);
                                        if (COMMENT_ID_RE.matcher(cand).matches()) cid=cand;
                                    } else if (pf==3 && s>0 && s<=4096) {
                                        body=readProtoStringField(raw,sp,s,1,768);
                                    }
                                } else if (!pIn.skipField(pt)) break;
                            }
                            if (!body.isEmpty()) {
                                JSONObject item=new JSONObject().put("text",body);
                                if (!cid.isEmpty()) item.put("id",cid);
                                comments.put(item);
                            }
                            return;
                        }
                        if (!dIn.skipField(dt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (Exception ignored) {}
    }

    private static void readWatchEndpoint(byte[] raw,int off,int len,ProtoState st) {
        // Verified in playlist_queue.proto & PlayAlbumSongsPatch: WatchEndpoint (48687757) -> video_id (1), playlist_id (2), index (3)
        String vid="", pid="";
        int index=-1;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (f==1 && size==11) {
                        String cand=new String(raw,pos,size,StandardCharsets.US_ASCII);
                        if (VIDEO_ID_RE.matcher(cand).matches()) vid=cand;
                    } else if (f==2 && size>=2 && size<=128) {
                        String cand=new String(raw,pos,size,StandardCharsets.US_ASCII);
                        if (PLAYLIST_ID_RE.matcher(cand).matches()) pid=cand;
                    }
                } else if (f==3 && w==WireFormat.WIRETYPE_VARINT) {
                    int v=in.readUInt32();
                    if (v>=0 && v<50000) index=v;
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (!vid.isEmpty()) {
            if (!pid.isEmpty()) st.putPlaylistTrack(pid,vid,index);
            else st.putThumb(vid,"");
        }
    }

    private static String extractBrowseIdFromCommandHolder(byte[] raw,int off,int len) {
        // InnertubeCommandHolder -> innertubeCommand (169495254) -> browseEndpoint (48687626) -> browseId (2)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==169495254 && s>=4) return extractBrowseIdFromCommandHolder(raw,p,s);
                    if (f==48687626 && s>=4) {
                        String bid=readProtoStringField(raw,p,s,2,128);
                        if (!bid.isEmpty()) return bid;
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return "";
    }

    private static void readBrowseEndpoint(byte[] raw,int off,int len,ProtoState st) {
        // Verified in element_texts.proto & guide_response.proto: BrowseEndpoint (48687626) -> browseId (2), canonicalBaseUrl (4)
        String bid="", canonical="";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (f==2 && size>=2 && size<=128) {
                        bid=new String(raw,pos,size,StandardCharsets.US_ASCII);
                    } else if (f==4 && size>=2 && size<=160) {
                        canonical=new String(raw,pos,size,StandardCharsets.UTF_8);
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (bid.isEmpty()) return;
        if (CHANNEL_ID_RE.matcher(bid).matches()) {
            String handle="";
            int at=canonical.indexOf("/@");
            if (at>=0) {
                String cand=canonical.substring(at+1);
                if (HANDLE_RE.matcher(cand).matches()) handle=cand;
            }
            st.putChannel(bid,"",handle);
        } else if ((bid.startsWith("VL") || bid.startsWith("MPREb_") || bid.startsWith("OLAK5uy_"))
                && PLAYLIST_ID_RE.matcher(bid).matches() && st.playlistLinks.size()<24) {
            st.playlistLinks.add(bid);
        }
    }

    private static void readCompactChannelModel(byte[] raw,int off,int len,ProtoState st) {
        // Verified in element_texts.proto & live SearchResponse:
        // CompactChannelModel (463210517) -> data (1) -> name (2), subscribers (3), videoCount (4), endpoint (5), handle (10), badge/a11y (27)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int dSize=in.readRawVarint32();
                    if (dSize<=0 || dSize>len-in.getTotalBytesRead()) return;
                    int dPos=off+in.getTotalBytesRead();
                    String name="", handle="", cid="", subs="", vids="", badge="";
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,dPos,dSize);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        int df=WireFormat.getTagFieldNumber(dt), dw=WireFormat.getTagWireType(dt);
                        if (dw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int s=dIn.readRawVarint32();
                            if (s<0 || s>dSize-dIn.getTotalBytesRead()) break;
                            int sp=dPos+dIn.getTotalBytesRead();
                            dIn.skipRawBytes(s);
                            if (df==2 && s>0 && s<=256) name=ArchiveText.clean(new String(raw,sp,s,StandardCharsets.UTF_8),128);
                            else if (df==3 && s>0 && s<=96) subs=ArchiveText.clean(new String(raw,sp,s,StandardCharsets.UTF_8),64);
                            else if (df==4 && s>0 && s<=96) vids=ArchiveText.clean(new String(raw,sp,s,StandardCharsets.UTF_8),64);
                            else if (df==27 && s>0 && s<=192) badge=ArchiveText.clean(new String(raw,sp,s,StandardCharsets.UTF_8),128);
                            else if (df==10 && s>0 && s<=128) {
                                String cand=ArchiveText.clean(new String(raw,sp,s,StandardCharsets.UTF_8),100);
                                if (HANDLE_RE.matcher(cand).matches()) handle=cand;
                            } else if (df==5 && s>=4 && s<=4096) {
                                String bid=extractBrowseIdFromCommandHolder(raw,sp,s);
                                if (CHANNEL_ID_RE.matcher(bid).matches()) cid=bid;
                            }
                        } else if (!dIn.skipField(dt)) break;
                    }
                    if (!cid.isEmpty()) {
                        ChannelInfo info=st.putChannel(cid,name,handle);
                        if (info!=null) {
                            if (info.subscribers.isEmpty() && !subs.isEmpty()) info.subscribers=subs;
                            if (info.videoCount.isEmpty() && !vids.isEmpty()) info.videoCount=vids;
                            if (info.badge.isEmpty() && !badge.isEmpty()) info.badge=badge;
                        }
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readCompactPlaylistModel(byte[] raw,int off,int len,ProtoState st) {
        if (st.playlistLabels.size()>=24) return;
        // Verified in feed_card_layout.proto: CompactPlaylistModel (202672916) -> data (16) -> accessibilityText (5)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==16 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead()) {
                        String label=readProtoStringField(raw,off+in.getTotalBytesRead(),s,5,160);
                        if (!label.isEmpty()) st.playlistLabels.add(label);
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readPostModel(byte[] raw,int off,int len,boolean isPoll,boolean isShelf,ProtoState st) {
        if (st.posts.length()>=12) return;
        // Verified in element_texts.proto: PostModel/VideoPostModel/PollPostModel/ShelfPostModel
        String author="", cid="", text="";
        JSONArray pollOptions=new JSONArray();
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            int dataField=isShelf?4:1;
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==dataField && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int dSize=in.readRawVarint32();
                    if (dSize<=0 || dSize>len-in.getTotalBytesRead()) return;
                    int dPos=off+in.getTotalBytesRead();
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,dPos,dSize);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        int df=WireFormat.getTagFieldNumber(dt), dw=WireFormat.getTagWireType(dt);
                        if (dw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int s=dIn.readRawVarint32();
                            if (s<0 || s>dSize-dIn.getTotalBytesRead()) break;
                            int sp=dPos+dIn.getTotalBytesRead();
                            dIn.skipRawBytes(s);
                            if (df==1) {
                                // Post (1)
                                CodedInputStream pIn=CodedInputStream.newInstance(raw,sp,s);
                                while (!pIn.isAtEnd()) {
                                    int pt=pIn.readTag();
                                    if (pt==0) break;
                                    int pf=WireFormat.getTagFieldNumber(pt), pw=WireFormat.getTagWireType(pt);
                                    if (pw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                        int ps=pIn.readRawVarint32();
                                        if (ps<0 || ps>s-pIn.getTotalBytesRead()) break;
                                        int pp=sp+pIn.getTotalBytesRead();
                                        pIn.skipRawBytes(ps);
                                        if (!isShelf && pf==3) {
                                            // PostHeader (3) -> PostAuthor (2) -> name (1), endpoint (3)
                                            String[] ac=readPostAuthorHolder(raw,pp,ps,2);
                                            author=ac[0]; cid=ac[1];
                                        } else if (!isShelf && pf==4) {
                                            // PostText (4) -> AttributedText (1) -> content (1)
                                            text=readNestedAttributed(raw,pp,ps,1,768);
                                        } else if (isShelf && pf==1) {
                                            // ShelfPostHeader (1) -> authorRow (2) -> PostAuthor (1)
                                            CodedInputStream hIn=CodedInputStream.newInstance(raw,pp,ps);
                                            while (!hIn.isAtEnd()) {
                                                int ht=hIn.readTag();
                                                if (ht==0) break;
                                                if (WireFormat.getTagFieldNumber(ht)==2 && WireFormat.getTagWireType(ht)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                                    int rs=hIn.readRawVarint32();
                                                    if (rs>0 && rs<=ps-hIn.getTotalBytesRead()) {
                                                        String[] ac=readPostAuthorHolder(raw,pp+hIn.getTotalBytesRead(),rs,1);
                                                        author=ac[0]; cid=ac[1];
                                                    }
                                                    break;
                                                }
                                                if (!hIn.skipField(ht)) break;
                                            }
                                        } else if (isShelf && pf==2) {
                                            // ShelfPostBody (2) -> ShelfPostText (3) -> AttributedText (7) -> content (1)
                                            CodedInputStream bIn=CodedInputStream.newInstance(raw,pp,ps);
                                            while (!bIn.isAtEnd()) {
                                                int bt=bIn.readTag();
                                                if (bt==0) break;
                                                if (WireFormat.getTagFieldNumber(bt)==3 && WireFormat.getTagWireType(bt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                                    int ts=bIn.readRawVarint32();
                                                    if (ts>0 && ts<=ps-bIn.getTotalBytesRead())
                                                        text=readNestedAttributed(raw,pp+bIn.getTotalBytesRead(),ts,7,768);
                                                    break;
                                                }
                                                if (!bIn.skipField(bt)) break;
                                            }
                                        }
                                    } else if (!pIn.skipField(pt)) break;
                                }
                            } else if (isPoll && df==6) {
                                readPollOptions(raw,sp,s,pollOptions);
                            }
                        } else if (!dIn.skipField(dt)) break;
                    }
                    break;
                }
                if (!in.skipField(tag)) break;
            }
            if (!text.isEmpty() || pollOptions.length()>0) {
                String pKey=author+"|"+text;
                if (st.postKeys.add(pKey)) {
                    JSONObject item=new JSONObject();
                    if (!author.isEmpty()) item.put("author",author);
                    if (!cid.isEmpty()) {
                        item.put("channel_id",cid);
                        st.putChannel(cid,author,"");
                    }
                    if (!text.isEmpty()) item.put("text",text);
                    if (pollOptions.length()>0) item.put("poll_options",pollOptions);
                    st.posts.put(item);
                }
            }
        } catch (Exception ignored) {}
    }

    private static String[] readPostAuthorHolder(byte[] raw,int off,int len,int authorField) {
        String name="", cid="";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==authorField && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<=0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    CodedInputStream aIn=CodedInputStream.newInstance(raw,p,s);
                    while (!aIn.isAtEnd()) {
                        int at=aIn.readTag();
                        if (at==0) break;
                        int af=WireFormat.getTagFieldNumber(at), aw=WireFormat.getTagWireType(at);
                        if (aw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int as=aIn.readRawVarint32();
                            if (as<0 || as>s-aIn.getTotalBytesRead()) break;
                            int ap=p+aIn.getTotalBytesRead();
                            aIn.skipRawBytes(as);
                            if (af==1 && as>0 && as<=256) name=ArchiveText.clean(new String(raw,ap,as,StandardCharsets.UTF_8),128);
                            else if (af==3 && as>=4 && as<=4096) {
                                String bid=extractBrowseIdFromCommandHolder(raw,ap,as);
                                if (CHANNEL_ID_RE.matcher(bid).matches()) cid=bid;
                            }
                        } else if (!aIn.skipField(at)) break;
                    }
                    break;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return new String[]{name,cid};
    }

    private static String readNestedAttributed(byte[] raw,int off,int len,int attrField,int maxLen) {
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==attrField && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead())
                        return readProtoStringField(raw,off+in.getTotalBytesRead(),s,1,maxLen);
                    return "";
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return "";
    }

    private static void readPollOptions(byte[] raw,int off,int len,JSONArray out) {
        // PollPostAttachment -> poll (1768) -> options (1) -> option (1767) -> text (1)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd() && out.length()<8) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1768 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int ps=in.readRawVarint32();
                    if (ps<=0 || ps>len-in.getTotalBytesRead()) return;
                    int pp=off+in.getTotalBytesRead();
                    CodedInputStream pIn=CodedInputStream.newInstance(raw,pp,ps);
                    while (!pIn.isAtEnd() && out.length()<8) {
                        int pt=pIn.readTag();
                        if (pt==0) break;
                        if (WireFormat.getTagFieldNumber(pt)==1 && WireFormat.getTagWireType(pt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int os=pIn.readRawVarint32();
                            if (os<=0 || os>ps-pIn.getTotalBytesRead()) break;
                            int op=pp+pIn.getTotalBytesRead();
                            pIn.skipRawBytes(os);
                            CodedInputStream oIn=CodedInputStream.newInstance(raw,op,os);
                            while (!oIn.isAtEnd()) {
                                int ot=oIn.readTag();
                                if (ot==0) break;
                                if (WireFormat.getTagFieldNumber(ot)==1767 && WireFormat.getTagWireType(ot)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int ts=oIn.readRawVarint32();
                                    if (ts>0 && ts<=os-oIn.getTotalBytesRead()) {
                                        String opt=readProtoStringField(raw,op+oIn.getTotalBytesRead(),ts,1,128);
                                        if (!opt.isEmpty()) out.put(opt);
                                    }
                                    break;
                                }
                                if (!oIn.skipField(ot)) break;
                            }
                        } else if (!pIn.skipField(pt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static int readVideoThumbnailProgressPct(byte[] raw,int off,int len) {
        // Verified in watch_progress.proto: VideoThumbnail.progress (field 5, float 0..1)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==5 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_FIXED32) {
                    float f=in.readFloat();
                    if (f>0f && f<=1.01f) return Math.max(1,Math.min(100,Math.round(f*100f)));
                    return 0;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return 0;
    }

    private static int findOverlayProgressPct(byte[] raw,int off,int len,int depth) {
        // Verified in watch_progress.proto: ThumbnailOverlayProgressBarViewModel (1222) -> progress (field 1, float 0..100 or 0..1)
        if (depth>6 || len<=0) return 0;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==1222 && s>=5 && s<=64) {
                        CodedInputStream pIn=CodedInputStream.newInstance(raw,p,s);
                        while (!pIn.isAtEnd()) {
                            int pt=pIn.readTag();
                            if (pt==0) break;
                            if (WireFormat.getTagFieldNumber(pt)==1 && WireFormat.getTagWireType(pt)==WireFormat.WIRETYPE_FIXED32) {
                                float v=pIn.readFloat();
                                if (v>0f && v<=1.01f) return Math.max(1,Math.min(100,Math.round(v*100f)));
                                if (v>1.01f && v<=100.5f) return Math.max(1,Math.min(100,Math.round(v)));
                                return 0;
                            }
                            if (!pIn.skipField(pt)) break;
                        }
                    } else if (s>=4 && s<=16384 && (f==1036 || f==2 || f==1214 || f==36905 || f==1 || f==168777401 || f==5 || f==413471385)) {
                        int nested=findOverlayProgressPct(raw,p,s,depth+1);
                        if (nested>0) return nested;
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return 0;
    }

    private static void readListVideoData(byte[] raw,int off,int len,ProtoState st) {
        // Shared by GridVideoModel (234662488 -> 1) and CompactVideoModel (232971250 -> 25 -> 1)
        String id="", title="", sub="";
        int prog=0;
        CodedInputStream vIn=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!vIn.isAtEnd()) {
                int vt=vIn.readTag();
                if (vt==0) break;
                int vf=WireFormat.getTagFieldNumber(vt), vw=WireFormat.getTagWireType(vt);
                if (vw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=vIn.readRawVarint32();
                    if (s<0 || s>len-vIn.getTotalBytesRead()) break;
                    int sp=off+vIn.getTotalBytesRead();
                    vIn.skipRawBytes(s);
                    if (vf==1) {
                        if (id.isEmpty()) id=findFirstThumbVideoId(raw,sp,s,0);
                        if (prog==0) prog=readVideoThumbnailProgressPct(raw,sp,s);
                    } else if (vf==21) {
                        String[] ts=extractLockupTitleAndSubtitle(raw,sp,s);
                        if (title.isEmpty() && !ts[0].isEmpty()) title=ts[0];
                        if (sub.isEmpty() && !ts[1].isEmpty()) sub=ts[1];
                    } else if (vf==2) {
                        CodedInputStream mIn=CodedInputStream.newInstance(raw,sp,s);
                        while (!mIn.isAtEnd()) {
                            int mt=mIn.readTag();
                            if (mt==0) break;
                            int mf=WireFormat.getTagFieldNumber(mt), mw=WireFormat.getTagWireType(mt);
                            if (mw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int ms=mIn.readRawVarint32();
                                if (ms<0 || ms>s-mIn.getTotalBytesRead()) break;
                                int mp=sp+mIn.getTotalBytesRead();
                                mIn.skipRawBytes(ms);
                                if (mf==1 && title.isEmpty()) title=readStringOrAttributed(raw,mp,ms,160);
                                else if (mf==2 && sub.isEmpty()) sub=readStringOrAttributed(raw,mp,ms,160);
                            } else if (!mIn.skipField(mt)) break;
                        }
                    }
                } else if (!vIn.skipField(vt)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (!id.isEmpty()) {
            st.putTitle(id,title);
            st.putSubtitle(id,sub);
            if (prog>0) st.putProgress(id,prog);
        }
    }

    private static void readVideoWithContextModel(byte[] raw,int off,int len,ProtoState st) {
        if (st.cardTitles.size()>=MAX_PROTO_CARDS) return;
        // Verified in element_texts.proto: VideoWithContextModel (232954548) -> data (18) -> videoData (1)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==18 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int dSize=in.readRawVarint32();
                    if (dSize<=0 || dSize>len-in.getTotalBytesRead()) return;
                    int dPos=off+in.getTotalBytesRead();
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,dPos,dSize);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        if (WireFormat.getTagFieldNumber(dt)==1 && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int vSize=dIn.readRawVarint32();
                            if (vSize<=0 || vSize>dSize-dIn.getTotalBytesRead()) return;
                            int vPos=dPos+dIn.getTotalBytesRead();
                            String id="", title="", sub="", dur="";
                            int prog=0;
                            CodedInputStream vIn=CodedInputStream.newInstance(raw,vPos,vSize);
                            while (!vIn.isAtEnd()) {
                                int vt=vIn.readTag();
                                if (vt==0) break;
                                int vf=WireFormat.getTagFieldNumber(vt), vw=WireFormat.getTagWireType(vt);
                                if (vw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int s=vIn.readRawVarint32();
                                    if (s<0 || s>vSize-vIn.getTotalBytesRead()) break;
                                    int sp=vPos+vIn.getTotalBytesRead();
                                    vIn.skipRawBytes(s);
                                    if (vf==1) {
                                        if (id.isEmpty()) id=findFirstThumbVideoId(raw,sp,s,0);
                                        if (dur.isEmpty()) dur=readProtoStringField(raw,sp,s,2,24);
                                        if (prog==0) prog=readVideoThumbnailProgressPct(raw,sp,s);
                                    } else if (vf==21) {
                                        String[] ts=extractLockupTitleAndSubtitle(raw,sp,s);
                                        if (title.isEmpty() && !ts[0].isEmpty()) title=ts[0];
                                        if (sub.isEmpty() && !ts[1].isEmpty()) sub=ts[1];
                                    } else if (vf==2) {
                                        if (title.isEmpty()) title=readProtoStringField(raw,sp,s,1,160);
                                        if (sub.isEmpty()) sub=readProtoStringField(raw,sp,s,3,160);
                                    }
                                } else if (!vIn.skipField(vt)) break;
                            }
                            if (!id.isEmpty()) {
                                st.putTitle(id,title);
                                st.putSubtitle(id,sub);
                                st.putDuration(id,dur);
                                if (prog>0) st.putProgress(id,prog);
                            }
                            return;
                        }
                        if (!dIn.skipField(dt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readShortsLockupViewModel(byte[] raw,int off,int len,ProtoState st) {
        if (st.cardTitles.size()>=MAX_PROTO_CARDS) return;
        // Verified in element_texts.proto: ShortsLockupViewModel (518308277) -> title (22 -> 1 -> 1), metadata (23 -> 1 -> 1)
        String id=findFirstThumbVideoId(raw,off,len,0);
        if (id.isEmpty()) return;
        String title="", author="";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==22 && title.isEmpty()) title=readNestedAttributed(raw,p,s,1,160);
                    else if (f==23 && author.isEmpty()) author=readNestedAttributed(raw,p,s,1,128);
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        st.putTitle(id,title);
        st.putAuthor(id,author);
    }

    private static void readLockupViewModel(byte[] raw,int off,int len,ProtoState st) {
        String id="", title="", sub="";
        int prog=0;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (f==4 && size==11) {
                        String cand=new String(raw,pos,size,StandardCharsets.US_ASCII);
                        if (VIDEO_ID_RE.matcher(cand).matches()) id=cand;
                    } else if (f==2 && size>=8 && size<=32768 && prog==0) {
                        prog=findOverlayProgressPct(raw,pos,size,0);
                    } else if (f==3 && size>=4 && size<=16384) {
                        String[] ts=extractLockupTitleAndSubtitle(raw,pos,size);
                        title=ts[0]; sub=ts[1];
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (!id.isEmpty()) {
            st.putTitle(id,title);
            st.putSubtitle(id,sub);
            if (prog>0) st.putProgress(id,prog);
        }
    }

    private static String[] extractLockupTitleAndSubtitle(byte[] raw,int off,int len) {
        String title="", sub="";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==8178 && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<=0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    CodedInputStream mIn=CodedInputStream.newInstance(raw,pos,size);
                    while (!mIn.isAtEnd()) {
                        int mTag=mIn.readTag();
                        if (mTag==0) break;
                        int mf=WireFormat.getTagFieldNumber(mTag), mw=WireFormat.getTagWireType(mTag);
                        if (mw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int tSize=mIn.readRawVarint32();
                            if (tSize<0 || tSize>size-mIn.getTotalBytesRead()) break;
                            int tPos=pos+mIn.getTotalBytesRead();
                            mIn.skipRawBytes(tSize);
                            if (mf==1 && tSize>0 && title.isEmpty()) {
                                title=readProtoStringField(raw,tPos,tSize,1,160);
                            } else if (mf==3 && tSize>0 && sub.isEmpty()) {
                                sub=extractContentMetadataSubtitle(raw,tPos,tSize);
                            }
                        } else if (!mIn.skipField(mTag)) break;
                    }
                    break;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return new String[]{title,sub};
    }

    private static String extractContentMetadataSubtitle(byte[] raw,int off,int len) {
        // ContentMetadata -> ContentMetadataViewModel (514549827) -> metadataRows (1) -> metadataParts (1) -> text (2) -> content (1)
        StringBuilder sb=new StringBuilder();
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==514549827 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<=0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    CodedInputStream vmIn=CodedInputStream.newInstance(raw,p,s);
                    while (!vmIn.isAtEnd() && sb.length()<180) {
                        int vt=vmIn.readTag();
                        if (vt==0) break;
                        if (WireFormat.getTagFieldNumber(vt)==1 && WireFormat.getTagWireType(vt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int rs=vmIn.readRawVarint32();
                            if (rs<0 || rs>s-vmIn.getTotalBytesRead()) break;
                            int rp=p+vmIn.getTotalBytesRead();
                            vmIn.skipRawBytes(rs);
                            CodedInputStream rIn=CodedInputStream.newInstance(raw,rp,rs);
                            while (!rIn.isAtEnd() && sb.length()<180) {
                                int rt=rIn.readTag();
                                if (rt==0) break;
                                if (WireFormat.getTagFieldNumber(rt)==1 && WireFormat.getTagWireType(rt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int ps=rIn.readRawVarint32();
                                    if (ps<0 || ps>rs-rIn.getTotalBytesRead()) break;
                                    int pp=rp+rIn.getTotalBytesRead();
                                    rIn.skipRawBytes(ps);
                                    String part=readNestedAttributed(raw,pp,ps,2,96);
                                    if (!part.isEmpty()) {
                                        if (sb.length()>0) sb.append(" · ");
                                        sb.append(part);
                                    }
                                } else if (!rIn.skipField(rt)) break;
                            }
                        } else if (!vmIn.skipField(vt)) break;
                    }
                    break;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return ArchiveText.clean(sb.toString(),180);
    }

    private static String protoText(app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Text t,int maxLen) {
        if (t==null) return "";
        if (t.hasSimpleText() && !t.getSimpleText().isEmpty()) return ArchiveText.clean(t.getSimpleText(),maxLen);
        if (t.getRunsCount()==0) return "";
        StringBuilder b=new StringBuilder();
        for (int i=0;i<Math.min(16,t.getRunsCount()) && b.length()<maxLen;i++) {
            String s=t.getRuns(i).getText();
            if (!s.isEmpty()) b.append(s,0,Math.min(maxLen-b.length(),s.length()));
        }
        return ArchiveText.clean(b.toString(),maxLen);
    }

    static JSONObject readPlaylistPanelBytes(byte[] raw,String fallbackVideoId,String fallbackPlaylistId) {
        if (raw==null || raw.length==0) return null;
        ProtoState st=new ProtoState("playlist_panel",false);
        readPlaylistPanel(raw,0,raw.length,st);
        JSONObject panel=st.panel;
        if (panel==null) return null;
        try {
            if (!panel.has("playlist_id") && fallbackPlaylistId!=null && PLAYLIST_ID_RE.matcher(fallbackPlaylistId).matches()) {
                panel.put("playlist_id",fallbackPlaylistId);
                if (fallbackPlaylistId.startsWith("RD")) panel.put("is_mix",true);
            }
            if (!panel.has("selected_video") && AudioSegmentStore.isSafeVideoId(fallbackVideoId))
                panel.put("selected_video",fallbackVideoId);
            JSONArray cards=new JSONArray();
            int rank=0;
            for (var e:st.thumbs.entrySet()) {
                rank++;
                String vid=e.getKey();
                JSONObject c=new JSONObject().put("id",vid).put("rank",rank);
                if (!e.getValue().isEmpty()) c.put("thumbnail",e.getValue());
                String title=st.cardTitles.get(vid);
                if (title!=null && !title.isEmpty()) c.put("title",title);
                String author=st.cardAuthors.get(vid);
                if (author!=null && !author.isEmpty()) c.put("author",author);
                cards.put(c);
            }
            if (cards.length()>0) panel.put("cards",cards);
            return panel;
        } catch (Exception ignored) { return null; }
    }

    private static void readPlaylistPanel(byte[] raw,int off,int len,ProtoState st) {
        if (st.panel!=null) return;
        try {
            var panel=app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Panel
                    .parseFrom(CodedInputStream.newInstance(raw,off,len));
            if (panel.getItemsCount()==0) return;
            JSONArray panelIds=new JSONArray();
            String selectedVideo="";
            int selectedIdx=-1;
            String pid=panel.getPlaylistId();
            if (!PLAYLIST_ID_RE.matcher(pid).matches()) pid="";
            for (int i=0;i<Math.min(panel.getItemsCount(),MAX_PROTO_CARDS);i++) {
                var item=panel.getItems(i);
                if (!item.hasVideo()) continue;
                var v=item.getVideo();
                String vid=v.getVideoId();
                if (!AudioSegmentStore.isSafeVideoId(vid)) continue;
                if (v.getSelected() && selectedVideo.isEmpty()) {
                    selectedVideo=vid;
                    selectedIdx=panelIds.length();
                }
                panelIds.put(vid);
                String thumbPath="";
                if (v.hasThumbnails() && v.getThumbnails().getImagesCount()>0) {
                    String u=v.getThumbnails().getImages(0).getUrl();
                    Matcher m=PUBLIC_THUMB.matcher(u);
                    if (m.matches()) thumbPath=m.group(1);
                }
                st.putThumb(vid,thumbPath);
                st.putTitle(vid,protoText(v.hasTitle()?v.getTitle():null,160));
                st.putAuthor(vid,protoText(v.hasShortBylineText()?v.getShortBylineText():null,128));
                if (!pid.isEmpty()) st.putPlaylistTrack(pid,vid,i);
            }
            if (panelIds.length()==0) return;
            String pTitle=ArchiveText.clean(panel.getTitle(),160);
            boolean isMix=isMixPlaylistId(pid) || pTitle.startsWith("Mix -") || pTitle.startsWith("My Mix");
            JSONObject out=new JSONObject()
                    .put("is_mix",isMix)
                    .put("items",panelIds)
                    .put("main_size",panelIds.length())
                    .put("current_index",selectedIdx>=0?selectedIdx:panel.getSelectedIndex());
            if (!pid.isEmpty()) out.put("playlist_id",pid);
            if (!pTitle.isEmpty()) out.put("title",pTitle);
            if (panel.getVideoCount()>0) out.put("total_count",panel.getVideoCount());
            if (!selectedVideo.isEmpty()) out.put("selected_video",selectedVideo);
            st.panel=out;
        } catch (Exception ignored) {}
    }

    private static void readYtmListItem(byte[] raw,int off,int len,ProtoState st) {
        // Verified on ANDROID_MUSIC Album/Playlist/Search: model 410090561 -> item (1) -> title (2), subtitle (3), onTap (4)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<=0 || s>len-in.getTotalBytesRead()) return;
                    int p=off+in.getTotalBytesRead();
                    String title="", sub="", vid="", pid="", cid="";
                    int idx=-1;
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,p,s);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        int df=WireFormat.getTagFieldNumber(dt), dw=WireFormat.getTagWireType(dt);
                        if (dw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int ds=dIn.readRawVarint32();
                            if (ds<0 || ds>s-dIn.getTotalBytesRead()) break;
                            int dp=p+dIn.getTotalBytesRead();
                            dIn.skipRawBytes(ds);
                            if (df==2 && ds>0 && ds<=384 && title.isEmpty())
                                title=readStringOrAttributed(raw,dp,ds,160);
                            else if (df==3 && ds>0 && ds<=384 && sub.isEmpty())
                                sub=readStringOrAttributed(raw,dp,ds,160);
                            else if (df==4 && ds>=8 && ds<=4096) {
                                String[] w=extractCommandWatchOrBrowse(raw,dp,ds);
                                if (!w[0].isEmpty()) {
                                    vid=w[0]; pid=w[1];
                                    try { idx=Integer.parseInt(w[2]); } catch (NumberFormatException ignored) {}
                                } else if (!w[3].isEmpty()) {
                                    cid=w[3];
                                }
                            }
                        } else if (!dIn.skipField(dt)) break;
                    }
                    if (!vid.isEmpty()) {
                        if (!pid.isEmpty()) st.putPlaylistTrack(pid,vid,idx);
                        else st.putThumb(vid,"");
                        st.putTitle(vid,title);
                        st.putSubtitle(vid,sub);
                    } else if (!cid.isEmpty() && CHANNEL_ID_RE.matcher(cid).matches()) {
                        ChannelInfo ch=st.putChannel(cid,title,"");
                        if (ch!=null && !sub.isEmpty() && sub.contains("monthly") && ch.monthlyAudience.isEmpty())
                            ch.monthlyAudience=sub;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static String[] extractCommandWatchOrBrowse(byte[] raw,int off,int len) {
        // Returns {videoId, playlistId, indexStr, browseId}
        String[] res=new String[]{"","","-1",""};
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==169495254 && s>=4) return extractCommandWatchOrBrowse(raw,p,s);
                    if (f==48687757 && s>=8) {
                        CodedInputStream wIn=CodedInputStream.newInstance(raw,p,s);
                        while (!wIn.isAtEnd()) {
                            int wt=wIn.readTag();
                            if (wt==0) break;
                            int wf=WireFormat.getTagFieldNumber(wt), ww=WireFormat.getTagWireType(wt);
                            if (ww==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int ws=wIn.readRawVarint32();
                                if (ws<0 || ws>s-wIn.getTotalBytesRead()) break;
                                int wp=p+wIn.getTotalBytesRead();
                                wIn.skipRawBytes(ws);
                                if (wf==1 && ws==11) {
                                    String cand=new String(raw,wp,ws,StandardCharsets.US_ASCII);
                                    if (VIDEO_ID_RE.matcher(cand).matches()) res[0]=cand;
                                } else if (wf==2 && ws>=2 && ws<=128) {
                                    String cand=new String(raw,wp,ws,StandardCharsets.US_ASCII);
                                    if (PLAYLIST_ID_RE.matcher(cand).matches()) res[1]=cand;
                                }
                            } else if (wf==3 && ww==WireFormat.WIRETYPE_VARINT) {
                                int v=wIn.readUInt32();
                                if (v>=0 && v<50000) res[2]=Integer.toString(v);
                            } else if (!wIn.skipField(wt)) break;
                        }
                        return res;
                    }
                    if (f==48687626 && s>=4) {
                        res[3]=readProtoStringField(raw,p,s,2,128);
                        return res;
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return res;
    }

    private static void readYtmAlbumCard(byte[] raw,int off,int len,int wrapperField,ProtoState st) {
        // Verified on ANDROID_MUSIC: model 404005902 (1 -> 3 -> title 1, sub 2, tap 4, pl 11.2) & model 1297 (1 -> 2 -> title 2, sub 3, tap 4, pl 17.2)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<=0 || s>len-in.getTotalBytesRead()) return;
                    int p=off+in.getTotalBytesRead();
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,p,s);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        if (WireFormat.getTagFieldNumber(dt)==wrapperField && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int cs=dIn.readRawVarint32();
                            if (cs<=0 || cs>s-dIn.getTotalBytesRead()) return;
                            int cp=p+dIn.getTotalBytesRead();
                            String title="", sub="", plId="", bid="";
                            int tField=wrapperField==3?1:2, sField=wrapperField==3?2:3, plField=wrapperField==3?11:17;
                            CodedInputStream cIn=CodedInputStream.newInstance(raw,cp,cs);
                            while (!cIn.isAtEnd()) {
                                int ct=cIn.readTag();
                                if (ct==0) break;
                                int cf=WireFormat.getTagFieldNumber(ct), cw=WireFormat.getTagWireType(ct);
                                if (cw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int fs=cIn.readRawVarint32();
                                    if (fs<0 || fs>cs-cIn.getTotalBytesRead()) break;
                                    int fp=cp+cIn.getTotalBytesRead();
                                    cIn.skipRawBytes(fs);
                                    if (cf==tField && title.isEmpty()) title=readStringOrAttributed(raw,fp,fs,160);
                                    else if (cf==sField && sub.isEmpty()) sub=readStringOrAttributed(raw,fp,fs,160);
                                    else if (cf==4 && fs>=4 && fs<=4096) bid=extractBrowseIdFromCommandHolder(raw,fp,fs);
                                    else if (cf==plField && fs>=4 && fs<=256) plId=readProtoStringField(raw,fp,fs,2,128);
                                } else if (!cIn.skipField(ct)) break;
                            }
                            if (!plId.isEmpty() && PLAYLIST_ID_RE.matcher(plId).matches()) {
                                if (!title.isEmpty()) st.playlistTitles.putIfAbsent(plId,title);
                                if (st.playlistLinks.size()<24) st.playlistLinks.add(plId);
                            } else if (!bid.isEmpty() && (bid.startsWith("MPREb_") || bid.startsWith("VL"))) {
                                if (st.playlistLinks.size()<24) st.playlistLinks.add(bid);
                            }
                            if (!title.isEmpty() && st.playlistLabels.size()<24) {
                                st.playlistLabels.add(sub.isEmpty()?title:ArchiveText.clean(title+" · "+sub,160));
                            }
                            return;
                        }
                        if (!dIn.skipField(dt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readYtmPageHeader(byte[] raw,int off,int len,ProtoState st) {
        // Verified on ANDROID_MUSIC: model 373186255 -> 14 -> 1 (title)
        if (!st.pageTitle.isEmpty()) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==14 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead()) {
                        String title=readProtoStringField(raw,off+in.getTotalBytesRead(),s,1,160);
                        if (!title.isEmpty()) st.pageTitle=title;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readYtmFooter(byte[] raw,int off,int len,ProtoState st) {
        // Verified on ANDROID_MUSIC: model 434852498 -> 1 -> 2 ("19 songs • 1 hour, 17 minutes")
        if (!st.pageMetadata.isEmpty()) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead()) {
                        String meta=readProtoStringField(raw,off+in.getTotalBytesRead(),s,2,160);
                        if (!meta.isEmpty()) st.pageMetadata=meta;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readYtmShelfHeader(byte[] raw,int off,int len,ProtoState st) {
        // Verified on ANDROID_MUSIC: model 405953475 -> 5 -> 1 ("Top songs", "Albums", etc.)
        if (st.shelves.size()>=24) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==5 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead()) {
                        String title=readProtoStringField(raw,off+in.getTotalBytesRead(),s,1,128);
                        if (!title.isEmpty()) st.shelves.add(title);
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readYtmArtistHeader(byte[] raw,int off,int len,ProtoState st) {
        // Verified on ANDROID_MUSIC Artist page: 1258 -> 3.2.20 (channelId), 5/14 (subscribers), 15 (monthly audience)
        String cid="", subs="", monthly="";
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==3 && s>=12) {
                        CodedInputStream sIn=CodedInputStream.newInstance(raw,p,s);
                        while (!sIn.isAtEnd()) {
                            int stg=sIn.readTag();
                            if (stg==0) break;
                            if (WireFormat.getTagFieldNumber(stg)==2 && WireFormat.getTagWireType(stg)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int ss=sIn.readRawVarint32();
                                if (ss>0 && ss<=s-sIn.getTotalBytesRead()) {
                                    String cand=readProtoStringField(raw,p+sIn.getTotalBytesRead(),ss,20,64);
                                    if (CHANNEL_ID_RE.matcher(cand).matches()) cid=cand;
                                }
                                break;
                            }
                            if (!sIn.skipField(stg)) break;
                        }
                    } else if ((f==5 || f==14) && subs.isEmpty() && s>0 && s<=128) {
                        subs=ArchiveText.clean(new String(raw,p,s,StandardCharsets.UTF_8),64);
                    } else if (f==15 && monthly.isEmpty() && s>0 && s<=128) {
                        monthly=ArchiveText.clean(new String(raw,p,s,StandardCharsets.UTF_8),64);
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (!cid.isEmpty()) {
            ChannelInfo ch=st.putChannel(cid,st.pageTitle,"");
            if (ch!=null) {
                if (ch.subscribers.isEmpty() && !subs.isEmpty()) ch.subscribers=subs;
                if (ch.monthlyAudience.isEmpty() && !monthly.isEmpty()) ch.monthlyAudience=monthly;
            }
        }
    }

    private static void readPageHeaderViewModel(byte[] raw,int off,int len,ProtoState st) {
        // Verified on YT Playlist/Channel: PageHeaderViewModel (508686415) -> title (2 -> 509603841 -> 1 -> 1), metadata (4 -> 514549827), desc (6 -> 524902670 -> 997 -> 2)
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==2 && st.pageTitle.isEmpty() && s>=4) {
                        CodedInputStream tIn=CodedInputStream.newInstance(raw,p,s);
                        while (!tIn.isAtEnd()) {
                            int tt=tIn.readTag();
                            if (tt==0) break;
                            if (WireFormat.getTagFieldNumber(tt)==509603841 && WireFormat.getTagWireType(tt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int ts=tIn.readRawVarint32();
                                if (ts>0 && ts<=s-tIn.getTotalBytesRead())
                                    st.pageTitle=readNestedAttributed(raw,p+tIn.getTotalBytesRead(),ts,1,160);
                                break;
                            }
                            if (!tIn.skipField(tt)) break;
                        }
                    } else if (f==4 && st.pageMetadata.isEmpty() && s>=4) {
                        String meta=extractContentMetadataSubtitle(raw,p,s);
                        if (!meta.isEmpty()) st.pageMetadata=meta;
                    } else if (f==6 && st.pageDescription.isEmpty() && s>=4) {
                        CodedInputStream dIn=CodedInputStream.newInstance(raw,p,s);
                        while (!dIn.isAtEnd()) {
                            int dt=dIn.readTag();
                            if (dt==0) break;
                            if (WireFormat.getTagFieldNumber(dt)==524902670 && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int ds=dIn.readRawVarint32();
                                if (ds>0 && ds<=s-dIn.getTotalBytesRead()) {
                                    int dp=p+dIn.getTotalBytesRead();
                                    CodedInputStream bIn=CodedInputStream.newInstance(raw,dp,ds);
                                    while (!bIn.isAtEnd()) {
                                        int bt=bIn.readTag();
                                        if (bt==0) break;
                                        if (WireFormat.getTagFieldNumber(bt)==997 && WireFormat.getTagWireType(bt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                            int bs=bIn.readRawVarint32();
                                            if (bs>0 && bs<=ds-bIn.getTotalBytesRead()) {
                                                String desc=readProtoStringField(raw,dp+bIn.getTotalBytesRead(),bs,2,1024);
                                                if (desc.startsWith("Description. ")) desc=desc.substring("Description. ".length());
                                                if (!desc.isEmpty()) st.pageDescription=desc;
                                            }
                                            break;
                                        }
                                        if (!bIn.skipField(bt)) break;
                                    }
                                }
                                break;
                            }
                            if (!dIn.skipField(dt)) break;
                        }
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readVideoMetadataCarousel(byte[] raw,int off,int len,ProtoState st) {
        // Verified on YT NextResponse: model 408379376 -> data (1) -> carouselTitleDatas (1) -> title (1)="Comments", count (2)="2.4M"
        if (!st.commentCount.isEmpty()) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==1 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<=0 || s>len-in.getTotalBytesRead()) return;
                    int p=off+in.getTotalBytesRead();
                    CodedInputStream dIn=CodedInputStream.newInstance(raw,p,s);
                    while (!dIn.isAtEnd()) {
                        int dt=dIn.readTag();
                        if (dt==0) break;
                        if (WireFormat.getTagFieldNumber(dt)==1 && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int ts=dIn.readRawVarint32();
                            if (ts<0 || ts>s-dIn.getTotalBytesRead()) break;
                            int tp=p+dIn.getTotalBytesRead();
                            dIn.skipRawBytes(ts);
                            String label=readProtoStringField(raw,tp,ts,1,64);
                            String count=readProtoStringField(raw,tp,ts,2,32);
                            if (!count.isEmpty() && ("Comments".equalsIgnoreCase(label) || count.matches("[0-9.,]+[KMBkmb]?"))) {
                                st.commentCount=count;
                                return;
                            }
                        } else if (!dIn.skipField(dt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readInfoCardTeaser(byte[] raw,int off,int len,ProtoState st) {
        // Verified on YT NextResponse: model 504877364 -> 4 -> 1 -> 1 -> 1 (teaser title)
        if (st.infoCards.size()>=12) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==4 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s>0 && s<=len-in.getTotalBytesRead()) {
                        int p=off+in.getTotalBytesRead();
                        CodedInputStream aIn=CodedInputStream.newInstance(raw,p,s);
                        while (!aIn.isAtEnd()) {
                            int at=aIn.readTag();
                            if (at==0) break;
                            if (WireFormat.getTagFieldNumber(at)==1 && WireFormat.getTagWireType(at)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                int as=aIn.readRawVarint32();
                                if (as>0 && as<=s-aIn.getTotalBytesRead()) {
                                    String t=readNestedAttributed(raw,p+aIn.getTotalBytesRead(),as,1,128);
                                    if (!t.isEmpty()) st.infoCards.add(t);
                                }
                                return;
                            }
                            if (!aIn.skipField(at)) break;
                        }
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static String decodeEntityKeyId(String encodedKey) {
        if (encodedKey==null || encodedKey.isEmpty() || encodedKey.length()>256) return "";
        try {
            String unescaped=encodedKey.replace("%3D","=").replace("%3d","=").replace("%2B","+").replace("%2F","/");
            byte[] decoded=java.util.Base64.getDecoder().decode(unescaped.replace('-','+').replace('_','/'));
            return readProtoStringField(decoded,0,decoded.length,2,128);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static void readFrameworkUpdates(byte[] raw,int off,int len,ProtoState st) {
        // Verified on YT NextResponse: field 777 -> 1 (EntityBatchUpdate, 4-15KB) -> repeated 1 (Mutation)
        // NEVER recurse into 777.2 (2-9MB Litho template bundle).
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==1 && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int bSize=in.readRawVarint32();
                    if (bSize<=0 || bSize>len-in.getTotalBytesRead()) return;
                    int bPos=off+in.getTotalBytesRead();
                    CodedInputStream bIn=CodedInputStream.newInstance(raw,bPos,bSize);
                    int mutCount=0;
                    while (!bIn.isAtEnd() && mutCount<64) {
                        int mt=bIn.readTag();
                        if (mt==0) break;
                        if (WireFormat.getTagFieldNumber(mt)==1 && WireFormat.getTagWireType(mt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int ms=bIn.readRawVarint32();
                            if (ms<0 || ms>bSize-bIn.getTotalBytesRead()) break;
                            int mp=bPos+bIn.getTotalBytesRead();
                            bIn.skipRawBytes(ms);
                            mutCount++;
                            readEntityMutation(raw,mp,ms,st);
                        } else if (!bIn.skipField(mt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readEntityMutation(byte[] raw,int off,int len,ProtoState st) {
        String key="";
        int pOff=-1, pLen=0;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==1 && s>0 && s<=256) key=new String(raw,p,s,StandardCharsets.US_ASCII);
                    else if (f==3 && s>0) { pOff=p; pLen=s; }
                } else if (!in.skipField(tag)) break;
            }
            if (pOff<0 || pLen<=0) return;
            CodedInputStream pIn=CodedInputStream.newInstance(raw,pOff,pLen);
            int pt=pIn.readTag();
            if (pt==0 || WireFormat.getTagWireType(pt)!=WireFormat.WIRETYPE_LENGTH_DELIMITED) return;
            int entityType=WireFormat.getTagFieldNumber(pt);
            int es=pIn.readRawVarint32();
            if (es<=0 || es>pLen-pIn.getTotalBytesRead()) return;
            int ep=pOff+pIn.getTotalBytesRead();
            String eid=decodeEntityKeyId(key);
            switch (entityType) {
                case 51 -> { // SubscriptionStateEntity: field 2 = subscribed (0/1)
                    if (CHANNEL_ID_RE.matcher(eid).matches()) {
                        int sub=readVarintField(raw,ep,es,2,-1);
                        if (sub==0 || sub==1) {
                            ChannelInfo ch=st.putChannel(eid,"","");
                            if (ch!=null) ch.subscribed=(sub==1);
                        }
                    }
                }
                case 140 -> { // SubscriptionNotificationStateEntity: field 2 = bell state
                    if (CHANNEL_ID_RE.matcher(eid).matches()) {
                        int bell=readVarintField(raw,ep,es,2,-1);
                        if (bell>=0 && bell<=10) {
                            ChannelInfo ch=st.putChannel(eid,"","");
                            if (ch!=null) ch.bellState=bell;
                        }
                    }
                }
                case 62 -> { // LikeStatusEntity: field 2 = 0 (LIKE), 1 (DISLIKE), 2 (INDIFFERENT)
                    if (VIDEO_ID_RE.matcher(eid).matches()) {
                        int ls=readVarintField(raw,ep,es,2,-1);
                        if (ls>=0 && ls<=2) {
                            if (st.entityVideoId.isEmpty()) st.entityVideoId=eid;
                            st.likeStatus=ls==0?"like":ls==1?"dislike":"indifferent";
                        }
                    }
                }
                case 445 -> { // LikeCountEntity: field 12 = exact untruncated like count
                    if (VIDEO_ID_RE.matcher(eid).matches()) {
                        long likes=readLongVarintField(raw,ep,es,12,-1L);
                        if (likes>=0) {
                            if (st.entityVideoId.isEmpty()) st.entityVideoId=eid;
                            st.exactLikeCount=likes;
                        }
                    }
                }
                case 274 -> readMacroMarkersEntity(raw,ep,es,eid,st);
            }
        } catch (Exception ignored) {}
    }

    private static int readVarintField(byte[] raw,int off,int len,int targetField,int fallback) {
        long v=readLongVarintField(raw,off,len,targetField,fallback);
        return v>=Integer.MIN_VALUE && v<=Integer.MAX_VALUE?(int)v:fallback;
    }

    private static long readLongVarintField(byte[] raw,int off,int len,int targetField,long fallback) {
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==targetField && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_VARINT)
                    return in.readInt64();
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return fallback;
    }

    private static void readMacroMarkersEntity(byte[] raw,int off,int len,String eid,ProtoState st) {
        // Verified on YT NextResponse: [274] -> videoId (3), markersList (4) -> markerType (1: 1=comments/concepts, 2=chapters, 3=heatmap), repeated markers (2)
        String vid="";
        int listOff=-1, listLen=0;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int s=in.readRawVarint32();
                    if (s<0 || s>len-in.getTotalBytesRead()) break;
                    int p=off+in.getTotalBytesRead();
                    in.skipRawBytes(s);
                    if (f==3 && s==11) {
                        String cand=new String(raw,p,s,StandardCharsets.US_ASCII);
                        if (VIDEO_ID_RE.matcher(cand).matches()) vid=cand;
                    } else if (f==4 && s>0) { listOff=p; listLen=s; }
                } else if (!in.skipField(tag)) break;
            }
            if (vid.isEmpty() || listOff<0) return;
            if (st.entityVideoId.isEmpty()) st.entityVideoId=vid;
            int markerType=0;
            JSONArray heatScores=null;
            long heatBucketMs=0;
            int[] peakTimes=new int[]{-1,-1,-1};
            int[] peakVals=new int[]{-1,-1,-1};
            JSONArray chapters=null;
            int timedCount=0;
            CodedInputStream lIn=CodedInputStream.newInstance(raw,listOff,listLen);
            while (!lIn.isAtEnd()) {
                int lt=lIn.readTag();
                if (lt==0) break;
                int lf=WireFormat.getTagFieldNumber(lt), lw=WireFormat.getTagWireType(lt);
                if (lf==1 && lw==WireFormat.WIRETYPE_VARINT) {
                    markerType=lIn.readUInt32();
                } else if (lf==2 && lw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int ms=lIn.readRawVarint32();
                    if (ms<0 || ms>listLen-lIn.getTotalBytesRead()) break;
                    int mp=listOff+lIn.getTotalBytesRead();
                    lIn.skipRawBytes(ms);
                    if (markerType==3) {
                        if (heatScores==null) heatScores=new JSONArray();
                        if (heatScores.length()<120) {
                            long startMs=0, durMs=0;
                            double score=-1;
                            CodedInputStream mIn=CodedInputStream.newInstance(raw,mp,ms);
                            while (!mIn.isAtEnd()) {
                                int mt=mIn.readTag();
                                if (mt==0) break;
                                int mf=WireFormat.getTagFieldNumber(mt), mw=WireFormat.getTagWireType(mt);
                                if (mf==3 && mw==WireFormat.WIRETYPE_VARINT) startMs=mIn.readInt64();
                                else if (mf==4 && mw==WireFormat.WIRETYPE_VARINT) durMs=mIn.readInt64();
                                else if (mf==5 && mw==WireFormat.WIRETYPE_FIXED64) score=mIn.readDouble();
                                else if (!mIn.skipField(mt)) break;
                            }
                            if (heatBucketMs==0 && durMs>0) heatBucketMs=durMs;
                            int pct=score>=0?Math.max(0,Math.min(100,(int)Math.round(score*100.0))):0;
                            heatScores.put(pct);
                            // Track top 3 peak timestamps (skip bucket 0 intro peak if later peaks exist)
                            if (heatScores.length()>1) {
                                int minSlot=0;
                                for (int k=1;k<3;k++) if (peakVals[k]<peakVals[minSlot]) minSlot=k;
                                if (pct>peakVals[minSlot]) { peakVals[minSlot]=pct; peakTimes[minSlot]=(int)Math.min(Integer.MAX_VALUE,startMs); }
                            }
                        }
                    } else if (markerType==2) {
                        if (chapters==null) chapters=new JSONArray();
                        if (chapters.length()<64) {
                            String title="";
                            long startMs=0, durMs=0;
                            CodedInputStream mIn=CodedInputStream.newInstance(raw,mp,ms);
                            while (!mIn.isAtEnd()) {
                                int mt=mIn.readTag();
                                if (mt==0) break;
                                int mf=WireFormat.getTagFieldNumber(mt), mw=WireFormat.getTagWireType(mt);
                                if (mf==2 && mw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int ts=mIn.readRawVarint32();
                                    if (ts>0 && ts<=ms-mIn.getTotalBytesRead()) {
                                        int tp=mp+mIn.getTotalBytesRead();
                                        mIn.skipRawBytes(ts);
                                        title=readNestedAttributed(raw,tp,ts,1,128);
                                    }
                                } else if (mf==3 && mw==WireFormat.WIRETYPE_VARINT) startMs=mIn.readInt64();
                                else if (mf==4 && mw==WireFormat.WIRETYPE_VARINT) durMs=mIn.readInt64();
                                else if (!mIn.skipField(mt)) break;
                            }
                            if (!title.isEmpty()) {
                                chapters.put(new JSONObject().put("t_ms",startMs).put("dur_ms",durMs).put("title",title));
                            }
                        }
                    } else if (markerType==1) {
                        timedCount++;
                    }
                } else if (!lIn.skipField(lt)) break;
            }
            if (markerType==3 && heatScores!=null && heatScores.length()>=5) {
                JSONObject hm=new JSONObject().put("bucket_ms",heatBucketMs).put("scores",heatScores);
                JSONArray peaks=new JSONArray();
                for (int k=0;k<3;k++) if (peakTimes[k]>=0 && peakVals[k]>0)
                    peaks.put(new JSONObject().put("t_ms",peakTimes[k]).put("score",peakVals[k]));
                if (peaks.length()>0) hm.put("peaks",peaks);
                st.heatmap=hm;
            } else if (markerType==2 && chapters!=null && chapters.length()>0) {
                st.chapters=chapters;
            } else if (markerType==1 && timedCount>0) {
                String k=eid.contains("COMMENT")?"comments":eid.contains("CONCEPT")?"concepts":eid.contains("QUIZ")?"quizzes":"timed";
                st.markerCounts.put(k,timedCount);
            }
        } catch (Exception ignored) {}
    }

    private static void scanProto(byte[] raw,int off,int len,int depth,ProtoState st) {
        if (depth>24 || st.budget<=0 || len<=0) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd() && st.budget>0) {
                int tag=in.readTag();
                if (tag==0) break;
                st.budget--;
                int f=WireFormat.getTagFieldNumber(tag), wire=WireFormat.getTagWireType(tag);
                if (depth==0 && f==2 && wire==WireFormat.WIRETYPE_VARINT && "search".equals(st.endpoint)) {
                    long est=in.readInt64();
                    if (est>=0) st.estimatedResults=est;
                    continue;
                }
                if (wire==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0) break;
                    int remainingBytes=len-in.getTotalBytesRead();
                    if (depth==0 && f==777) {
                        // Top-level frameworkUpdates: parse ONLY 777.1 (EntityBatchUpdate), even if 777.2 was truncated at 1 MiB.
                        int safeLen=Math.min(size,remainingBytes);
                        int pos=off+in.getTotalBytesRead();
                        if (safeLen>0) readFrameworkUpdates(raw,pos,safeLen,st);
                        if (size<=remainingBytes) in.skipRawBytes(size);
                        else break;
                        continue;
                    }
                    if (size>remainingBytes) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (f==50631000 && size>=16 && size<=512*1024) {
                        readPlaylistPanel(raw,pos,size,st);
                        continue;
                    } else if (f==48687757 && size>=12 && size<=4096) {
                        readWatchEndpoint(raw,pos,size,st);
                        continue;
                    } else if (f==48687626 && size>=4 && size<=4096) {
                        readBrowseEndpoint(raw,pos,size,st);
                        continue;
                    } else if (f==463210517 && size>=8 && size<=16384) {
                        readCompactChannelModel(raw,pos,size,st);
                        continue;
                    } else if (f==410090561 && size>=12 && size<=32768) {
                        readYtmListItem(raw,pos,size,st);
                        continue;
                    } else if (f==404005902 && size>=12 && size<=32768) {
                        readYtmAlbumCard(raw,pos,size,3,st);
                        continue;
                    } else if (f==1297 && size>=12 && size<=32768) {
                        readYtmAlbumCard(raw,pos,size,2,st);
                        continue;
                    } else if (f==373186255 && size>=12 && size<=32768) {
                        readYtmPageHeader(raw,pos,size,st);
                    } else if (f==434852498 && size>=6 && size<=4096) {
                        readYtmFooter(raw,pos,size,st);
                        continue;
                    } else if (f==405953475 && size>=6 && size<=16384) {
                        readYtmShelfHeader(raw,pos,size,st);
                    } else if (f==1258 && size>=12 && size<=16384) {
                        readYtmArtistHeader(raw,pos,size,st);
                        continue;
                    } else if (f==509923604 && size>=4 && size<=65536) {
                        if (st.pageTitle.isEmpty()) {
                            String pt=readProtoStringField(raw,pos,size,1,160);
                            if (!pt.isEmpty()) st.pageTitle=pt;
                        }
                    } else if (f==508686415 && size>=8 && size<=32768) {
                        readPageHeaderViewModel(raw,pos,size,st);
                    } else if (f==408379376 && size>=8 && size<=16384) {
                        readVideoMetadataCarousel(raw,pos,size,st);
                        continue;
                    } else if (f==504877364 && size>=8 && size<=8192) {
                        readInfoCardTeaser(raw,pos,size,st);
                        continue;
                    } else if (f==202672916 && size>=6 && size<=16384) {
                        readCompactPlaylistModel(raw,pos,size,st);
                    } else if (f==8179 && size>=16 && size<=65536) {
                        readLockupViewModel(raw,pos,size,st);
                    } else if (f==232954548 && size>=16 && size<=65536) {
                        readVideoWithContextModel(raw,pos,size,st);
                    } else if (f==234662488 && size>=12 && size<=65536) {
                        CodedInputStream gIn=CodedInputStream.newInstance(raw,pos,size);
                        try {
                            while (!gIn.isAtEnd()) {
                                int gt=gIn.readTag();
                                if (gt==0) break;
                                if (WireFormat.getTagFieldNumber(gt)==1 && WireFormat.getTagWireType(gt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int gs=gIn.readRawVarint32();
                                    if (gs>0 && gs<=size-gIn.getTotalBytesRead())
                                        readListVideoData(raw,pos+gIn.getTotalBytesRead(),gs,st);
                                    break;
                                }
                                if (!gIn.skipField(gt)) break;
                            }
                        } catch (java.io.IOException ignored) {}
                    } else if (f==232971250 && size>=12 && size<=65536) {
                        CodedInputStream cIn=CodedInputStream.newInstance(raw,pos,size);
                        try {
                            while (!cIn.isAtEnd()) {
                                int ct=cIn.readTag();
                                if (ct==0) break;
                                if (WireFormat.getTagFieldNumber(ct)==25 && WireFormat.getTagWireType(ct)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int cs=cIn.readRawVarint32();
                                    if (cs>0 && cs<=size-cIn.getTotalBytesRead()) {
                                        int cp=pos+cIn.getTotalBytesRead();
                                        CodedInputStream dIn=CodedInputStream.newInstance(raw,cp,cs);
                                        while (!dIn.isAtEnd()) {
                                            int dt=dIn.readTag();
                                            if (dt==0) break;
                                            if (WireFormat.getTagFieldNumber(dt)==1 && WireFormat.getTagWireType(dt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                                int vs=dIn.readRawVarint32();
                                                if (vs>0 && vs<=cs-dIn.getTotalBytesRead())
                                                    readListVideoData(raw,cp+dIn.getTotalBytesRead(),vs,st);
                                                break;
                                            }
                                            if (!dIn.skipField(dt)) break;
                                        }
                                    }
                                    break;
                                }
                                if (!cIn.skipField(ct)) break;
                            }
                        } catch (java.io.IOException ignored) {}
                    } else if (f==518308277 && size>=16 && size<=65536) {
                        readShortsLockupViewModel(raw,pos,size,st);
                    } else if ((f==229393850 || f==315733268) && size>=4 && size<=16384) {
                        readShelfHeader(raw,pos,size,1,st.shelves);
                    } else if (f==312131490 && size>=4 && size<=65536) {
                        // HorizontalShelfModel -> HorizontalShelfData (20) -> ShelfHeaderData (1) -> title (20)
                        CodedInputStream hIn=CodedInputStream.newInstance(raw,pos,size);
                        try {
                            while (!hIn.isAtEnd()) {
                                int ht=hIn.readTag();
                                if (ht==0) break;
                                if (WireFormat.getTagFieldNumber(ht)==20 && WireFormat.getTagWireType(ht)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                                    int hs=hIn.readRawVarint32();
                                    if (hs>0 && hs<=size-hIn.getTotalBytesRead())
                                        readShelfHeader(raw,pos+hIn.getTotalBytesRead(),hs,1,st.shelves);
                                    break;
                                }
                                if (!hIn.skipField(ht)) break;
                            }
                        } catch (java.io.IOException ignored) {}
                    } else if (f==2222 && size>=4 && size<=4096) {
                        readLithoChip(raw,pos,size,st.chips);
                        continue;
                    } else if (st.allowComments && f==203234692 && size>=4 && size<=16384) {
                        readCommentModel(raw,pos,size,st.comments);
                        continue;
                    } else if ((f==33555388 || f==33556213 || f==33556214 || f==33556567 || f==33562168)
                            && size>=12 && size<=32768) {
                        readPostModel(raw,pos,size,false,false,st);
                    } else if ((f==33557530 || f==33557531) && size>=12 && size<=32768) {
                        readPostModel(raw,pos,size,true,false,st);
                    } else if (f==263835042 && size>=12 && size<=32768) {
                        readPostModel(raw,pos,size,false,true,st);
                    }
                    if (size>=THUMB_PREFIX.length && size<=512 && hasPrefix(raw,pos,size)) {
                        String text=new String(raw,pos,size,StandardCharsets.UTF_8);
                        Matcher m=PUBLIC_THUMB.matcher(text);
                        if (m.matches()) st.putThumb(m.group(2),m.group(1));
                    } else if (size>=4 && size<=512*1024 && depth<24) {
                        scanProto(raw,pos,size,depth+1,st);
                    }
                } else {
                    if (!in.skipField(tag)) break;
                }
            }
        } catch (java.io.IOException ignored) {
            // Opaque binary bytes inside length-delimited fields are expected; ignore cleanly.
        }
    }

    private String label(JSONObject r,String key,int limit) {
        if (r==null) return "";
        Object field=r.opt(key);
        String text="";
        if (field instanceof String s) text=s;
        else if (field instanceof JSONObject o) {
            if (o.opt("simpleText") instanceof String s) text=s;
            else if (o.optJSONArray("runs")!=null) {
                var runs=o.optJSONArray("runs");
                StringBuilder b=new StringBuilder();
                for (int i=0;i<Math.min(32,runs.length()) && b.length()<limit;i++) {
                    var run=runs.optJSONObject(i);
                    if (run!=null && run.opt("text") instanceof String s)
                        b.append(s,0,Math.min(limit-b.length(),s.length()));
                }
                text=b.toString();
            }
        }
        String safe=ArchiveText.clean(text,Math.max(0,Math.min(limit,characters)));
        characters-=safe.length();
        return safe;
    }

    private void card(JSONObject r,int shelf,String kind) throws Exception {
        if (items.length()>=80) return;
        String id=r.optString("videoId","");
        if (id.isEmpty() && r.optJSONObject("playlistItemData")!=null)
            id=r.optJSONObject("playlistItemData").optString("videoId","");
        if (!id.matches("[a-zA-Z0-9_-]{11}")) return;
        JSONObject entry=new JSONObject().put("id",id).put("rank",items.length()+1).put("renderer",kind);
        if (shelf>=0) entry.put("shelf",shelf);
        String title=label(r,"title",160),reason=label(r,"recommendationReason",128);
        if (!title.isEmpty()) entry.put("title",title);
        if (!reason.isEmpty()) entry.put("reason",reason);
        var thumb=r.optJSONObject("thumbnail");
        var urls=thumb==null?null:thumb.optJSONArray("thumbnails");
        if (urls!=null && urls.optJSONObject(0)!=null) {
            try {
                URI u=URI.create(urls.optJSONObject(0).optString("url",""));
                // Strip ALL query parameters and accept only known public image paths.
                String path=u.getRawPath();
                if ("i.ytimg.com".equals(u.getHost()) && path!=null && path.length()<=128
                        && path.matches("/vi(_webp)?/"+id+"/[a-zA-Z0-9_-]+[.](jpg|webp)"))
                    entry.put("thumbnail",path);
            } catch (IllegalArgumentException ignored) {}
        }
        items.put(id);
        cards.put(entry);
    }

    private static String commentId(JSONObject r) {
        String id=r==null?"":r.optString("commentId","");
        return id.matches("[a-zA-Z0-9_.-]{1,128}")?id:null;
    }

    private void walk(Object node,int depth,int shelf,String parent,boolean reply) throws Exception {
        if (depth>30 || --remaining<0 || characters<=0) return;
        if (node instanceof JSONArray a) {
            for (int i=0;i<a.length() && remaining>0 && characters>0;i++) walk(a.opt(i),depth+1,shelf,parent,reply);
        } else if (node instanceof JSONObject o) {
            for (var iter=o.keys();iter.hasNext() && remaining>0 && characters>0;) {
                String key=iter.next();
                if (!allowSearch && (key.startsWith("search") || key.startsWith("musicSearch")
                        || key.equals("query") || key.equals("historySuggestionRenderer"))) continue;
                Object child=o.opt(key);
                int lane=shelf;
                String owner=parent;
                if (child instanceof JSONObject r) {
                    switch(key) {
                        case "shelfRenderer","musicShelfRenderer","musicCarouselShelfRenderer","richShelfRenderer" -> {
                            lane=-1;
                            if (shelves.length()<16) {
                                lane=shelves.length();
                                shelves.put(label(r,"title",128));
                            }
                        }
                        case "chipCloudChipRenderer" -> {
                            String title=label(r,"text",64);
                            if (!title.isEmpty() && chips.length()<24) chips.put(title);
                        }
                        case "videoRenderer","compactVideoRenderer","reelItemRenderer",
                             "playlistPanelVideoRenderer","musicResponsiveListItemRenderer" -> card(r,lane,key);
                        case "searchSuggestionRenderer","musicSearchSuggestionRenderer" -> {
                            if (!allowSearch) continue;
                            String title=label(r,"suggestion",128);
                            if (!title.isEmpty() && predictions.length()<16) predictions.put(title);
                        }
                        case "notificationRenderer","inlineSurveyRenderer","surveyRenderer" -> {
                            String title=label(r,key.equals("notificationRenderer")?"shortMessage":"question",192);
                            if (!title.isEmpty() && notices.length()<12)
                                notices.put(new JSONObject().put("type",key).put("label",title));
                        }
                        case "notificationActionRenderer","notificationTextRenderer" -> {
                            String title=label(r,key.equals("notificationActionRenderer")?"responseText":"successResponseText",192);
                            if (!title.isEmpty() && notices.length()<12)
                                notices.put(new JSONObject().put("type",key).put("label",title));
                        }
                        case "commentThreadRenderer" -> {
                            if (!allowComments) continue;
                            var comment=r.optJSONObject("comment");
                            owner=comment==null?null:commentId(comment.optJSONObject("commentRenderer"));
                        }
                        case "commentRenderer" -> {
                            if (!allowComments || comments.length()>=32) continue;
                            String text=label(r,"contentText",768);
                            if (!text.isEmpty()) {
                                JSONObject item=new JSONObject().put("id",commentId(r))
                                        .put("parent",reply?owner:null).put("text",text);
                                if (r.optJSONObject("pinnedCommentBadge")!=null) item.put("pinned",true);
                                if (r.opt("authorIsChannelOwner") instanceof Boolean creator) item.put("creator",creator);
                                comments.put(item);
                            }
                            continue;
                        }
                    }
                }
                walk(child,depth+1,lane,owner,reply || key.equals("replies"));
            }
        }
    }
}
