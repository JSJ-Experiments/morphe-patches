package app.morphe.extension.shared.archive;

import org.chromium.net.CronetException;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/** Transparent Cronet observer. Only bounded, allowlisted data leaves memory. */
public final class ArchiveResponse extends UrlRequest.Callback {
    private static final int MAX=1024*1024;
    private static final AtomicInteger active=new AtomicInteger();
    private static final ThreadPoolExecutor worker=new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4),r->{ Thread t=new Thread(r,"Archive-response");t.setDaemon(true);return t; });
    private final UrlRequest.Callback target;
    private final String kind,video;
    private final ArchiveText.Track track;
    private final Object owner=AuthUtils.getAccountEpoch(), profile=ListeningArchive.profileEpoch();
    private final long generation=ListeningArchive.currentGeneration();
    private final boolean comments=SharedYouTubeSettings.ARCHIVE_COMMENTS.get();
    private final boolean search=SharedYouTubeSettings.ARCHIVE_SEARCHES.get();
    private ByteArrayOutputStream bytes;
    private boolean skipped, truncated, isProto;
    private java.lang.ref.WeakReference<ByteBuffer> lastBuffer;
    private int resume;

    private ArchiveResponse(UrlRequest.Callback target,String kind,String video,ArchiveText.Track track) {
        this.target=target;
        this.kind=kind;
        this.video=video;
        this.track=track;
    }

    public static UrlRequest.Callback wrap(String url,UrlRequest.Callback target) {
        if (target==null || target instanceof ArchiveResponse || target instanceof UnhandledSampleCallback
                || url==null || url.length()>16384) return target;
        if (!(url.contains("/youtubei/v1/") || url.contains("/api/timedtext")
                || url.contains("/complete/search") || url.contains("ytimg.com/vi")
                || url.contains("img.youtube.com/vi"))) {
            return observeUnhandled(url, target);
        }
        try {
            if (!ListeningArchive.enabled() || ListeningArchive.profileEpoch()==null) return target;
            URI uri=URI.create(url);
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1) return target;
            String host=uri.getHost(),path=uri.getRawPath();
            if (SharedYouTubeSettings.ARCHIVE_ART.get()) {
                String thumbVid=Artwork.extractThumbnailVideoId(host,path);
                if (thumbVid!=null && !Artwork.hasCapturedRecently(thumbVid))
                    return new ArchiveResponse(target,"thumbnail",thumbVid,null);
            }
            if ("/complete/search".equals(path) && SharedYouTubeSettings.ARCHIVE_SEARCHES.get()
                    && ("suggestqueries.google.com".equals(host) || "www.youtube.com".equals(host)))
                return new ArchiveResponse(target,"complete/search","",null);
            if (!("youtubei.googleapis.com".equals(host) || "www.youtube.com".equals(host)
                    || "music.youtube.com".equals(host) || "youtube.com".equals(host))) {
                return observeUnhandled(url, target);
            }
            if ("/api/timedtext".equals(path)) {
                String video=param(url,"v"), lang=param(url,"lang"), translated=param(url,"tlang");
                if (!AudioSegmentStore.isSafeVideoId(video) || lang.isEmpty()) return target;
                boolean automatic="asr".equals(param(url,"kind"));
                String id=(automatic?"a.":".")+lang+(translated.isEmpty()?"":":"+translated);
                return new ArchiveResponse(target,"caption",video,new ArchiveText.Track(id,
                        translated.isEmpty()?lang:translated,automatic,"",false));
            }
            if (!path.startsWith("/youtubei/v1/")) return observeUnhandled(url, target);
            String endpoint=path.substring("/youtubei/v1/".length());
            return switch(endpoint) {
                case "player","next","get_watch","browse","browse/edit_playlist","get_queue","music/get_queue",
                     "reel/reel_watch_sequence","reel/reel_item_watch","updated_metadata","get_transcript",
                     "get_panel","playlist/get_add_to_playlist","guide","music/get_music_commentary",
                     "notification/get_notification_menu","feedback",
                     "like/like","like/dislike","like/removelike",
                     "subscription/subscribe","subscription/unsubscribe" ->
                        new ArchiveResponse(target,endpoint,"",null);
                case "comment/get_comments" -> SharedYouTubeSettings.ARCHIVE_COMMENTS.get()
                        ?new ArchiveResponse(target,endpoint,"",null):target;
                case "search","music/get_search_suggestions" -> SharedYouTubeSettings.ARCHIVE_SEARCHES.get()
                        ?new ArchiveResponse(target,endpoint,"",null):target;
                default -> observeUnhandled(url, target);
            };
        } catch (RuntimeException | LinkageError ignored) { return target; }
    }

    private static UrlRequest.Callback observeUnhandled(String url, UrlRequest.Callback target) {
        UnhandledEndpoints.EndpointStat stat = UnhandledEndpoints.recordHitAndAcquireSampler(url);
        return stat == null ? target : new UnhandledSampleCallback(target, stat);
    }

    private static final class UnhandledSampleCallback extends UrlRequest.Callback {
        private final UrlRequest.Callback target;
        private final UnhandledEndpoints.EndpointStat stat;
        private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        private final ByteArrayOutputStream sample = new ByteArrayOutputStream(1024);
        private java.lang.ref.WeakReference<ByteBuffer> lastBuffer;
        private int resume;
        private long totalBytes;

        UnhandledSampleCallback(UrlRequest.Callback target, UnhandledEndpoints.EndpointStat stat) {
            this.target = target;
            this.stat = stat;
        }

        private void release() {
            if (released.compareAndSet(false, true)) UnhandledEndpoints.releaseSampler();
        }

        @Override public void onRedirectReceived(UrlRequest r, UrlResponseInfo i, String location) throws Exception {
            release();
            target.onRedirectReceived(r, i, location);
        }

        @Override public void onResponseStarted(UrlRequest r, UrlResponseInfo i) throws Exception {
            try { stat.lastStatus = i.getHttpStatusCode(); } catch (Throwable ignored) {}
            target.onResponseStarted(r, i);
        }

        @Override public void onReadCompleted(UrlRequest r, UrlResponseInfo i, ByteBuffer data) throws Exception {
            try {
                int start = lastBuffer != null && lastBuffer.get() == data ? resume : 0;
                int count = data.position() - start;
                if (count > 0) {
                    totalBytes += count;
                    int avail = UnhandledEndpoints.MAX_SAMPLE_BYTES - sample.size();
                    if (avail > 0) ArchiveText.appendBounded(sample, data, start, Math.min(count, avail));
                }
            } catch (Throwable ignored) {}
            try {
                target.onReadCompleted(r, i, data);
            } finally {
                lastBuffer = new java.lang.ref.WeakReference<>(data);
                resume = data.position();
            }
        }

        @Override public void onSucceeded(UrlRequest r, UrlResponseInfo i) {
            try {
                UnhandledEndpoints.finishSample(stat, totalBytes, sample.toByteArray());
            } catch (Throwable ignored) {
            } finally {
                release();
            }
            target.onSucceeded(r, i);
        }

        @Override public void onFailed(UrlRequest r, UrlResponseInfo i, CronetException e) {
            release();
            target.onFailed(r, i, e);
        }

        @Override public void onCanceled(UrlRequest r, UrlResponseInfo i) {
            release();
            target.onCanceled(r, i);
        }
    }

    private static String param(String url,String key) {
        String value=StreamAudioCapture.extractQueryParam(url,key);
        return value!=null && value.matches("[A-Za-z0-9_-]{1,32}")?value:"";
    }

    private boolean valid() {
        return profile==ListeningArchive.profileEpoch() && owner==AuthUtils.getAccountEpoch()
                && generation==ListeningArchive.currentGeneration() && ListeningArchive.enabled();
    }

    private void drop() {
        skipped=true;
        if (bytes!=null) {
            bytes=null;
            active.decrementAndGet();
        }
    }

    @Override public void onRedirectReceived(UrlRequest r,UrlResponseInfo i,String location) throws Exception {
        drop();
        target.onRedirectReceived(r,i,location);
    }
    @Override public void onResponseStarted(UrlRequest r,UrlResponseInfo i) throws Exception {
        if (i.getHttpStatusCode()!=200) drop();
        target.onResponseStarted(r,i);
    }
    @Override public void onReadCompleted(UrlRequest r,UrlResponseInfo i,ByteBuffer data) throws Exception {
        try {
            if (!skipped && !truncated) {
                int start=lastBuffer!=null && lastBuffer.get()==data ? resume : 0;
                int count=data.position()-start;
                if (count<0 || !valid()) drop();
                else if (count>0) {
                    if (bytes==null) {
                        byte first=data.get(start);
                        boolean allowProto="player".equals(kind) || "browse/edit_playlist".equals(kind)
                                || "browse".equals(kind) || "next".equals(kind) || "get_watch".equals(kind)
                                || "search".equals(kind) || "get_queue".equals(kind) || "music/get_queue".equals(kind)
                                || "reel/reel_watch_sequence".equals(kind) || "reel/reel_item_watch".equals(kind)
                                || "updated_metadata".equals(kind) || "get_transcript".equals(kind)
                                || "get_panel".equals(kind) || "comment/get_comments".equals(kind)
                                || "playlist/get_add_to_playlist".equals(kind) || "guide".equals(kind)
                                || "music/get_music_commentary".equals(kind) || "thumbnail".equals(kind)
                                || kind.startsWith("like/") || kind.startsWith("subscription/");
                        boolean textStart=first=='{' || first=='[' || first=='<';
                        if (!textStart && !allowProto) skipped=true;
                        else if (active.incrementAndGet()>4) {
                            active.decrementAndGet();
                            skipped=true;
                        } else {
                            isProto=!textStart;
                            bytes=new ByteArrayOutputStream(Math.min(count,32768));
                        }
                    }
                    if (bytes!=null) {
                        int cap="thumbnail".equals(kind)?Artwork.MAX_PASSIVE_RAW_BYTES:MAX;
                        int avail=cap-bytes.size();
                        if (count<=avail) {
                            ArchiveText.append(bytes,data,start);
                        } else if (isProto && !"thumbnail".equals(kind) && !"player".equals(kind)
                                && !"reel/reel_item_watch".equals(kind) && !"browse/edit_playlist".equals(kind)) {
                            // Android /browse, /next, /search append 2-9 MB Litho templates in field 777.2 at the end.
                            // Keep the first 1 MiB (which holds 100% of contents, header, panels, and 777.1 entities).
                            if (avail>0) ArchiveText.appendBounded(bytes,data,start,avail);
                            truncated=true;
                        } else {
                            drop();
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) { drop(); }
        try {
            target.onReadCompleted(r,i,data);
        } finally {
            if (!skipped) {
                if (lastBuffer==null || lastBuffer.get()!=data) lastBuffer=new java.lang.ref.WeakReference<>(data);
                resume=data.position();
            }
        }
    }
    @Override public void onFailed(UrlRequest r,UrlResponseInfo i,CronetException e) {
        drop();
        target.onFailed(r,i,e);
    }
    @Override public void onCanceled(UrlRequest r,UrlResponseInfo i) {
        drop();
        target.onCanceled(r,i);
    }
    @Override public void onSucceeded(UrlRequest r,UrlResponseInfo i) {
        try {
            if (bytes!=null) {
                ByteArrayOutputStream response=bytes;
                bytes=null;
                var guard=new ListeningArchive.Guard(owner,profile,generation);
                var capture=new Capture(guard,kind,video,track,search,comments);
                try {
                    worker.execute(()->{
                        try { if (guard.valid()) capture.parse(response); }
                        catch (Exception ignored) { ListeningArchive.dropped.incrementAndGet(); }
                        finally { active.decrementAndGet(); }
                    });
                } catch (RuntimeException ignored) { active.decrementAndGet(); }
            }
        } finally { target.onSucceeded(r,i); }
    }

    /** With ordinary playback the app doesn't need the offline check. Do no
     * serialization on the player thread and never pin the app's response graph. */
    public static void nativePlayer(Object value) {
        try {
            if (!(value instanceof com.google.protobuf.MessageLite message) || !ListeningArchive.enabled()) return;
            var guard=ListeningArchive.guard();
            if (!guard.valid()) return;
            var ref=new java.lang.ref.WeakReference<>(message);
            worker.execute(()->{
                try {
                    var source=ref.get();
                    if (source==null || !guard.valid() || source.getSerializedSize()>MAX) return;
                    parseNative(guard,null,source.toByteArray());
                } catch (Exception | LinkageError ignored) { ListeningArchive.dropped.incrementAndGet(); }
            });
        } catch (RuntimeException | LinkageError ignored) {}
    }

    private static void parseNative(ListeningArchive.Guard guard,String expected,byte[] raw) throws Exception {
        if (!guard.valid()) return;
        var scope=new TextArchive.Scope(ListeningArchive.historyAccount(),guard.owner(),guard.profile(),guard.generation());
        if (!scope.valid() || scope.account().isEmpty()) return;
        var player=app.morphe.extension.shared.innertube.PlayerResponseOuterClass.PlayerResponse.parseFrom(raw);
        if (expected==null || expected.equals(player.getVideoDetails().getVideoId()))
            PlayerObservation.accept(guard,scope,player);
    }

    /** Reuse the immutable serialization already made by the app’s offline check. */
    public static void playerBytes(String video,byte[] raw) {
        try {
            if (raw==null || raw.length==0 || raw.length>MAX || !ListeningArchive.enabled()) return;
            var guard=ListeningArchive.guard();
            if (!guard.valid()) return;
            worker.execute(()->{
                try { parseNative(guard,video,raw); }
                catch (Exception | LinkageError ignored) { ListeningArchive.dropped.incrementAndGet(); }
            });
        } catch (RuntimeException | LinkageError ignored) {}
    }

    /** Reuse already-serialized WatchNext protobuf bytes (covers /get_watch and /next). */
    public static void nativeWatchNext(byte[] raw) {
        try {
            if (raw==null || raw.length==0 || raw.length>MAX || !ListeningArchive.enabled()) return;
            var guard=ListeningArchive.guard();
            if (!guard.valid()) return;
            boolean allowSearch=SharedYouTubeSettings.ARCHIVE_SEARCHES.get();
            boolean allowComments=SharedYouTubeSettings.ARCHIVE_COMMENTS.get();
            worker.execute(()->{
                try {
                    if (!guard.valid()) return;
                    var scope=new TextArchive.Scope(ListeningArchive.historyAccount(),guard.owner(),guard.profile(),guard.generation());
                    if (!scope.valid() || scope.account().isEmpty()) return;
                    JSONObject summary=FeedObservation.readProtobuf(raw,"watch_next",allowSearch,allowComments);
                    if (summary==null || !scope.valid()) return;
                    recordFeedSummary(scope,summary,"watch_next");
                } catch (Exception | LinkageError ignored) { ListeningArchive.dropped.incrementAndGet(); }
            });
        } catch (RuntimeException | LinkageError ignored) {}
    }

    private static volatile java.lang.ref.WeakReference<Object> lastPanelRef;
    private static volatile String lastPanelQueuePayload="";
    private static volatile ListeningArchive.Guard lastPanelQueueGuard;

    /** Read-only capture of YouTube's native Mix / Playlist panel off the main thread. */
    public static void nativePlaylistPanel(String currentVideoId,String playlistId,Object panelObj) {
        try {
            if (!(panelObj instanceof com.google.protobuf.MessageLite message) || !ListeningArchive.enabled()) return;
            var prev=lastPanelRef;
            if (prev!=null && prev.get()==panelObj) return;
            var guard=ListeningArchive.guard();
            if (!guard.valid()) return;
            lastPanelRef=new java.lang.ref.WeakReference<>(panelObj);
            var ref=new java.lang.ref.WeakReference<>(message);
            worker.execute(()->{
                try {
                    var source=ref.get();
                    if (source==null || !guard.valid() || source.getSerializedSize()>MAX) return;
                    var scope=new TextArchive.Scope(ListeningArchive.historyAccount(),guard.owner(),guard.profile(),guard.generation());
                    if (!scope.valid() || scope.account().isEmpty()) return;
                    JSONObject panel=FeedObservation.readPlaylistPanelBytes(source.toByteArray(),currentVideoId,playlistId);
                    if (panel==null || !scope.valid()) return;
                    var items=panel.optJSONArray("items");
                    if (items==null || items.length()==0) return;
                    String sel=panel.optString("selected_video","");
                    String cur=sel.isEmpty()?items.optString(0,""):sel;
                    JSONObject q=new JSONObject()
                            .put("source",panel.optBoolean("is_mix")?"yt_mix":"yt_playlist")
                            .put("current_index",panel.optInt("current_index",0))
                            .put("main",items)
                            .put("main_start",0)
                            .put("main_size",panel.optInt("main_size",items.length()));
                    if (panel.has("playlist_id")) q.put("playlist_id",panel.getString("playlist_id"));
                    if (panel.has("title")) q.put("title",panel.getString("title"));
                    if (panel.has("total_count")) q.put("total_count",panel.getInt("total_count"));
                    if (panel.optBoolean("is_mix")) q.put("is_mix",true);
                    String qPayload=q.toString();
                    if (guard.equals(lastPanelQueueGuard) && qPayload.equals(lastPanelQueuePayload)) return;
                    lastPanelQueueGuard=guard;
                    lastPanelQueuePayload=qPayload;
                    JSONObject feed=new JSONObject()
                            .put("source","playlist_panel")
                            .put("evidence","fetched")
                            .put("format","protobuf")
                            .put("items",items);
                    if (panel.has("cards")) feed.put("cards",panel.getJSONArray("cards"));
                    JSONObject metaPanel=new JSONObject().put("is_mix",panel.optBoolean("is_mix"));
                    if (panel.has("title")) metaPanel.put("title",panel.getString("title"));
                    if (panel.has("playlist_id")) metaPanel.put("playlist_id",panel.getString("playlist_id"));
                    feed.put("panel",metaPanel);
                    String feedBody=feed.toString();
                    ListeningArchive.execute(false,db->{
                        if (!scope.valid() || !scope.account().equals(ListeningArchive.historyAccount())) return;
                        long now=System.currentTimeMillis();
                        db.recordEvent(now,"queue_snapshot",cur,qPayload,scope.account());
                        if (feedBody.length()<=60000) db.recordEvent(now,"recommendations_fetched","",feedBody,scope.account());
                    });
                } catch (Exception | LinkageError ignored) { ListeningArchive.dropped.incrementAndGet(); }
            });
        } catch (RuntimeException | LinkageError ignored) {}
    }

    private static void recordFeedSummary(TextArchive.Scope scope,JSONObject summary,String kind) {
        String body=summary.toString();
        if (body.length()>60000) return;
        boolean sensitiveSearch=FeedObservation.privateSearch(kind) || summary.has("predictions");
        boolean sensitiveComments=summary.has("comments");
        ListeningArchive.execute(false,db->{
            if (!scope.valid() || !scope.account().equals(ListeningArchive.historyAccount())) return;
            if (sensitiveSearch && !SharedYouTubeSettings.ARCHIVE_SEARCHES.get()) return;
            if (sensitiveComments && !SharedYouTubeSettings.ARCHIVE_COMMENTS.get()) return;
            long now=System.currentTimeMillis();
            db.recordEvent(now,"recommendations_fetched","",body,scope.account());
            var panel=summary.optJSONObject("panel");
            if (panel!=null && panel.optJSONArray("items")!=null && panel.optJSONArray("items").length()>0) {
                try {
                    String cur=panel.optString("selected_video","");
                    if (cur.isEmpty()) cur=panel.getJSONArray("items").optString(0,"");
                    JSONObject q=new JSONObject()
                            .put("source",panel.optBoolean("is_mix")?"yt_mix":"yt_playlist")
                            .put("current_index",panel.optInt("current_index",0))
                            .put("main",panel.getJSONArray("items"))
                            .put("main_start",0)
                            .put("main_size",panel.optInt("main_size",panel.getJSONArray("items").length()));
                    if (panel.has("playlist_id")) q.put("playlist_id",panel.getString("playlist_id"));
                    if (panel.has("title")) q.put("title",panel.getString("title"));
                    if (panel.has("total_count")) q.put("total_count",panel.getInt("total_count"));
                    if (panel.optBoolean("is_mix")) q.put("is_mix",true);
                    db.recordEvent(now,"queue_snapshot",cur,q.toString(),scope.account());
                } catch (Exception ignored) {}
            }
            var playlists=summary.optJSONArray("playlists");
            if (playlists!=null && playlists.length()>0) {
                for (int i=0;i<Math.min(playlists.length(),6);i++) {
                    var pl=playlists.optJSONObject(i);
                    if (pl==null || pl.optInt("item_count",0)==0) continue;
                    try {
                        String pBody=new JSONObject(pl.toString()).put("source",kind).toString();
                        if (pBody.length()<=60000) db.recordEvent(now,"playlist_snapshot","",pBody,scope.account());
                    } catch (Exception ignored) {}
                }
            }
            var entities=summary.optJSONObject("entities");
            if (entities!=null) {
                String evVid=entities.optString("video_id","");
                if (AudioSegmentStore.isSafeVideoId(evVid)) {
                    try {
                        JSONObject meta=new JSONObject().put("source","next_entities");
                        if (entities.has("like_count")) meta.put("likeCount",entities.getLong("like_count"));
                        if (entities.has("like_status")) meta.put("like_status",entities.getString("like_status"));
                        if (entities.has("comment_count")) meta.put("commentCount",entities.getString("comment_count"));
                        if (entities.has("chapters")) meta.put("chapters",entities.getJSONArray("chapters"));
                        if (entities.has("heatmap")) meta.put("heatmap",entities.getJSONObject("heatmap"));
                        if (entities.has("marker_counts")) meta.put("marker_counts",entities.getJSONObject("marker_counts"));
                        if (meta.length()>1) {
                            String mBody=meta.toString();
                            if (mBody.length()<=32000) TextArchive.passive(db,scope,evVid,mBody,null,null);
                        }
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    private record Capture(ListeningArchive.Guard guard,String kind,String video,ArchiveText.Track track,
                           boolean search,boolean comments) {
        void parse(ByteArrayOutputStream bytes) throws Exception {
            var scope=new TextArchive.Scope(ListeningArchive.historyAccount(),guard.owner(),guard.profile(),guard.generation());
            if (!scope.valid() || scope.account().isEmpty()) return;
            byte[] raw=bytes.toByteArray();
            if ("thumbnail".equals(kind)) {
                Artwork.onPassiveBytes(guard,video,raw);
                return;
            }
            if ("browse/edit_playlist".equals(kind)) {
                var ids=FeedObservation.addedVideos(raw);
                if (!ids.isEmpty()) ListeningArchive.execute(false,db->{
                    if (!scope.valid() || !scope.account().equals(ListeningArchive.historyAccount())) return;
                    for (String id:ids) db.recordEvent(System.currentTimeMillis(),"playlist_added",id,"{}",scope.account());
                });
                return;
            }
            if (kind.startsWith("like/") || kind.startsWith("subscription/")) {
                String evKind=switch(kind) {
                    case "like/like" -> "like";
                    case "like/dislike" -> "dislike";
                    case "like/removelike" -> "unlike";
                    case "subscription/subscribe" -> "subscribe";
                    case "subscription/unsubscribe" -> "unsubscribe";
                    default -> "";
                };
                if (!evKind.isEmpty()) {
                    JSONObject summary=raw.length>0 && raw[0]=='{'
                            ?FeedObservation.read(new JSONObject(new String(raw,java.nio.charset.StandardCharsets.UTF_8)),kind,false,false)
                            :FeedObservation.readProtobuf(raw,kind,false,false);
                    String targetVid="";
                    if (summary!=null && summary.optJSONObject("entities")!=null)
                        targetVid=summary.optJSONObject("entities").optString("video_id","");
                    String fVid=AudioSegmentStore.isSafeVideoId(targetVid)?targetVid:"";
                    String fPayload=summary!=null && summary.toString().length()<=4096?summary.toString():"{}";
                    ListeningArchive.execute(false,db->{
                        if (!scope.valid() || !scope.account().equals(ListeningArchive.historyAccount())) return;
                        db.recordEvent(System.currentTimeMillis(),evKind,fVid,fPayload,scope.account());
                    });
                }
                return;
            }
            if ("player".equals(kind) && raw[0]!='{') {
                PlayerObservation.accept(guard,scope,
                        app.morphe.extension.shared.innertube.PlayerResponseOuterClass.PlayerResponse.parseFrom(raw));
                return;
            }
            if ("reel/reel_item_watch".equals(kind) && raw[0]!='{') {
                var reel=app.morphe.extension.shared.innertube.ReelItemWatchResponseOuterClass
                        .ReelItemWatchResponse.parseFrom(raw);
                if (reel.hasPlayerResponse()) PlayerObservation.accept(guard,scope,reel.getPlayerResponse());
                return;
            }
            String data=new String(raw,java.nio.charset.StandardCharsets.UTF_8);
            if (track!=null) {
                var lines=data.startsWith("<")?ArchiveText.xmlCues(data):ArchiveText.cues(new JSONObject(data));
                if (!lines.isEmpty()) ListeningArchive.execute(false,db->TextArchive.passive(db,scope,video,null,track,lines));
                return;
            }
            if ("player".equals(kind)) {
                JSONObject obj=new JSONObject(data);
                String id=obj.getJSONObject("videoDetails").getString("videoId");
                if (!AudioSegmentStore.isSafeVideoId(id)) return;
                PlayerObservation.remember(guard,id,ArchiveText.tracks(obj,id,""));
                String metadata=ArchiveText.metadata(obj,id).put("source","player_response").toString();
                ListeningArchive.execute(false,db->TextArchive.passive(db,scope,id,metadata,null,null));
            } else {
                boolean allowSearch=search && SharedYouTubeSettings.ARCHIVE_SEARCHES.get();
                boolean allowComments=comments && SharedYouTubeSettings.ARCHIVE_COMMENTS.get();
                JSONObject summary;
                if (raw[0]=='{' || raw[0]=='[') {
                    Object root=data.startsWith("[")?new org.json.JSONArray(data):new JSONObject(data);
                    summary=FeedObservation.read(root,kind,allowSearch,allowComments);
                } else {
                    summary=FeedObservation.readProtobuf(raw,kind,allowSearch,allowComments);
                }
                if (!scope.valid() || summary==null) return;
                recordFeedSummary(scope,summary,kind);
            }
        }
    }
}
