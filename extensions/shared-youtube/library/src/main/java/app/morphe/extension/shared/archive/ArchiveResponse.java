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

/** Transparent Cronet observer. Only bounded public metadata and subtitle fields leave memory. */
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
    private ByteArrayOutputStream bytes;
    private boolean skipped;

    private ArchiveResponse(UrlRequest.Callback target,String kind,String video,ArchiveText.Track track) {
        this.target=target;
        this.kind=kind;
        this.video=video;
        this.track=track;
    }

    public static UrlRequest.Callback wrap(String url,UrlRequest.Callback target) {
        if (target==null || target instanceof ArchiveResponse || url==null || url.length()>16384
                || !(url.contains("/youtubei/v1/") || url.contains("/api/timedtext"))) return target;
        try {
            if (!ListeningArchive.enabled() || ListeningArchive.profileEpoch()==null) return target;
            URI uri=URI.create(url);
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1) return target;
            String host=uri.getHost(),path=uri.getRawPath();
            if (!("youtubei.googleapis.com".equals(host) || "www.youtube.com".equals(host)
                    || "music.youtube.com".equals(host) || "youtube.com".equals(host))) return target;
            if ("/api/timedtext".equals(path)) {
                String video=param(url,"v"), lang=param(url,"lang"), translated=param(url,"tlang");
                if (!AudioSegmentStore.isSafeVideoId(video) || lang.isEmpty()) return target;
                boolean automatic="asr".equals(param(url,"kind"));
                String id=(automatic?"a.":".")+lang+(translated.isEmpty()?"":":"+translated);
                return new ArchiveResponse(target,"caption",video,new ArchiveText.Track(id,
                        translated.isEmpty()?lang:translated,automatic,"",false));
            }
            if (!path.startsWith("/youtubei/v1/")) return target;
            String endpoint=path.substring("/youtubei/v1/".length());
            return switch(endpoint) {
                case "player","next","browse","get_queue","reel/reel_watch_sequence" ->
                        new ArchiveResponse(target,endpoint,"",null);
                default -> target;
            };
        } catch (RuntimeException | LinkageError ignored) { return target; }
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
            if (!skipped) {
                int count=data.position();
                if (count>0 && bytes==null) {
                    if (active.incrementAndGet()>4) {
                        active.decrementAndGet();
                        skipped=true;
                    } else bytes=new ByteArrayOutputStream(Math.min(count,32768));
                }
                if (bytes!=null && count>0) {
                    if (!valid() || count>MAX-bytes.size() ||
                            (bytes.size()==0 && data.get(0)!='{' && data.get(0)!='[' && data.get(0)!='<')) drop();
                    else {
                        ByteBuffer copy=data.duplicate();
                        copy.flip();
                        byte[] buffer=new byte[count];
                        copy.get(buffer);
                        bytes.write(buffer,0,count);
                    }
                }
            }
        } catch (RuntimeException ignored) { drop(); }
        target.onReadCompleted(r,i,data);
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
                try {
                    worker.execute(()->{
                        try { if (valid()) parse(response.toString("UTF-8")); }
                        catch (Exception ignored) {}
                        finally { active.decrementAndGet(); }
                    });
                } catch (RuntimeException ignored) { active.decrementAndGet(); }
            }
        } finally { target.onSucceeded(r,i); }
    }

    private void parse(String data) throws Exception {
        var scope=new TextArchive.Scope(ListeningArchive.historyAccount(),owner,profile,generation);
        if (!scope.valid() || scope.account().isEmpty()) return;
        if (track!=null) {
            var lines=data.startsWith("<")?ArchiveText.xmlCues(data):ArchiveText.cues(new JSONObject(data));
            if (!lines.isEmpty()) ListeningArchive.execute(false,db->TextArchive.passive(db,scope,video,null,track,lines));
            return;
        }
        JSONObject obj=new JSONObject(data);
        if ("player".equals(kind)) {
            String id=obj.getJSONObject("videoDetails").getString("videoId");
            if (!AudioSegmentStore.isSafeVideoId(id)) return;
            String metadata=ArchiveText.metadata(obj,id).put("source","player_response").toString();
            ListeningArchive.execute(false,db->TextArchive.passive(db,scope,id,metadata,null,null));
        } else {
            JSONObject summary=ArchiveText.suggestions(obj,kind);
            if (scope.valid() && summary!=null)
                ListeningArchive.recordEvent("recommendations_fetched",null,summary.toString());
        }
    }
}
