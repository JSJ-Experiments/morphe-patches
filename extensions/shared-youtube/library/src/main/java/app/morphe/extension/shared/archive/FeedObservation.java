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

    /**
     * Strictly allowlisted protobuf wire scan for native Android InnerTube responses.
     * Only canonical public i.ytimg.com video thumbnails (query stripped) and their 11-char video IDs leave memory.
     */
    static JSONObject readProtobuf(byte[] raw,String endpoint,boolean search) throws Exception {
        if (raw==null || raw.length==0 || (!search && privateSearch(endpoint))) return null;
        var seen=new LinkedHashMap<String,String>();
        int[] budget={12000};
        scanProto(raw,0,raw.length,0,budget,seen);
        if (seen.isEmpty()) return null;
        JSONArray items=new JSONArray(), cards=new JSONArray();
        int rank=0;
        for (var e:seen.entrySet()) {
            rank++;
            items.put(e.getKey());
            cards.put(new JSONObject().put("id",e.getKey()).put("rank",rank).put("thumbnail",e.getValue()));
        }
        return new JSONObject().put("source",endpoint).put("evidence","fetched").put("format","protobuf")
                .put("items",items).put("cards",cards);
    }

    private static boolean hasPrefix(byte[] raw,int off,int len) {
        if (len<THUMB_PREFIX.length) return false;
        for (int i=0;i<THUMB_PREFIX.length;i++) if (raw[off+i]!=THUMB_PREFIX[i]) return false;
        return true;
    }

    private static void scanProto(byte[] raw,int off,int len,int depth,int[] budget,LinkedHashMap<String,String> seen) {
        if (depth>24 || budget[0]<=0 || seen.size()>=80 || len<=0) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd() && budget[0]>0 && seen.size()<80) {
                int tag=in.readTag();
                if (tag==0) break;
                budget[0]--;
                int wire=WireFormat.getTagWireType(tag);
                if (wire==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (size>=THUMB_PREFIX.length && size<=512 && hasPrefix(raw,pos,size)) {
                        String text=new String(raw,pos,size,StandardCharsets.UTF_8);
                        Matcher m=PUBLIC_THUMB.matcher(text);
                        if (m.matches()) seen.putIfAbsent(m.group(2),m.group(1));
                    } else if (size>=4 && size<=512*1024 && depth<24) {
                        scanProto(raw,pos,size,depth+1,budget,seen);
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
