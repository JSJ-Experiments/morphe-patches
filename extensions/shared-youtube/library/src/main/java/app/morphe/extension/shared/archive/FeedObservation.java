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
     * Extracts:
     *  - Canonical public i.ytimg.com video thumbnails (query stripped) & 11-char video IDs.
     *  - Allowlisted LockupViewModel (8179), VideoWithContextModel (232954548), and ShortsLockupViewModel (518308277) titles.
     *  - Allowlisted PlaylistPanelRenderer (50631000) Mix / playlist queue panels (title, playlistId, ordered items, authors).
     *  - Allowlisted ShelfHeaderData titles (229393850 / 312131490 / 315733268 -> title field 20).
     *  - Allowlisted Litho filter chip labels (2222 -> 7 -> 515398970 -> 1).
     *  - Allowlisted CommentModel (203234692 -> 1 -> 2 -> id/content) only when comments capture is enabled.
     * Never retains tokens, visitorData, trackingParams, or signed URLs.
     */
    static JSONObject readProtobuf(byte[] raw,String endpoint,boolean search,boolean allowComments) throws Exception {
        if (raw==null || raw.length==0 || (!search && privateSearch(endpoint))) return null;
        var thumbs=new LinkedHashMap<String,String>();
        var cardTitles=new LinkedHashMap<String,String>();
        var cardAuthors=new LinkedHashMap<String,String>();
        var shelves=new java.util.LinkedHashSet<String>();
        var chips=new java.util.LinkedHashSet<String>();
        var comments=new JSONArray();
        JSONObject[] panelHolder={null};
        int[] budget={12000};
        scanProto(raw,0,raw.length,0,budget,allowComments,thumbs,cardTitles,cardAuthors,shelves,chips,comments,panelHolder);
        if (thumbs.isEmpty() && shelves.isEmpty() && chips.isEmpty() && comments.length()==0 && panelHolder[0]==null) return null;
        JSONObject out=new JSONObject().put("source",endpoint).put("evidence","fetched").put("format","protobuf");
        if (!thumbs.isEmpty()) {
            JSONArray items=new JSONArray(), cards=new JSONArray();
            int rank=0;
            for (var e:thumbs.entrySet()) {
                rank++;
                items.put(e.getKey());
                JSONObject c=new JSONObject().put("id",e.getKey()).put("rank",rank);
                if (!e.getValue().isEmpty()) c.put("thumbnail",e.getValue());
                String title=cardTitles.get(e.getKey());
                if (title!=null && !title.isEmpty()) c.put("title",title);
                String author=cardAuthors.get(e.getKey());
                if (author!=null && !author.isEmpty()) c.put("author",author);
                cards.put(c);
            }
            out.put("items",items).put("cards",cards);
        }
        if (panelHolder[0]!=null) out.put("panel",panelHolder[0]);
        if (!shelves.isEmpty()) {
            JSONArray sArr=new JSONArray();
            for (String s:shelves) sArr.put(s);
            out.put("shelves",sArr);
        }
        if (!chips.isEmpty()) {
            JSONArray cArr=new JSONArray();
            for (String ch:chips) cArr.put(ch);
            out.put("chips",cArr);
        }
        if (comments.length()>0) out.put("comments",comments);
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
        if (shelves.size()>=16) return;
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
                                        if (cand.matches("[A-Za-z0-9_.-]{1,128}")) cid=cand;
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

    private static void readVideoWithContextModel(byte[] raw,int off,int len,LinkedHashMap<String,String> cardTitles) {
        if (cardTitles.size()>=80) return;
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
                            String id="", title="";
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
                                    if (vf==1 && id.isEmpty()) id=findFirstThumbVideoId(raw,sp,s,0);
                                    else if (vf==21 && title.isEmpty()) title=extractLockupTitle(raw,sp,s);
                                    else if (vf==2 && title.isEmpty()) title=readProtoStringField(raw,sp,s,1,160);
                                } else if (!vIn.skipField(vt)) break;
                            }
                            if (!id.isEmpty() && !title.isEmpty()) cardTitles.putIfAbsent(id,title);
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

    private static void readShortsLockupViewModel(byte[] raw,int off,int len,LinkedHashMap<String,String> cardTitles) {
        if (cardTitles.size()>=80) return;
        // Verified in element_texts.proto: ShortsLockupViewModel (518308277) -> title (22) -> text (1) -> content (1)
        String id=findFirstThumbVideoId(raw,off,len,0);
        if (id.isEmpty()) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                if (WireFormat.getTagFieldNumber(tag)==22 && WireFormat.getTagWireType(tag)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int tSize=in.readRawVarint32();
                    if (tSize<=0 || tSize>len-in.getTotalBytesRead()) return;
                    int tPos=off+in.getTotalBytesRead();
                    CodedInputStream tIn=CodedInputStream.newInstance(raw,tPos,tSize);
                    while (!tIn.isAtEnd()) {
                        int tt=tIn.readTag();
                        if (tt==0) break;
                        if (WireFormat.getTagFieldNumber(tt)==1 && WireFormat.getTagWireType(tt)==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int aSize=tIn.readRawVarint32();
                            if (aSize>0 && aSize<=tSize-tIn.getTotalBytesRead()) {
                                String title=readProtoStringField(raw,tPos+tIn.getTotalBytesRead(),aSize,1,160);
                                if (!title.isEmpty()) cardTitles.putIfAbsent(id,title);
                            }
                            return;
                        }
                        if (!tIn.skipField(tt)) break;
                    }
                    return;
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
    }

    private static void readLockupViewModel(byte[] raw,int off,int len,LinkedHashMap<String,String> cardTitles) {
        String id="", title="";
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
                        if (cand.matches("[A-Za-z0-9_-]{11}")) id=cand;
                    } else if (f==3 && size>=4 && size<=16384) {
                        // LockupMetadata (3) -> LockupMetadataViewModel (8178) -> title AttributedString (1) -> content (1)
                        title=extractLockupTitle(raw,pos,size);
                    }
                } else if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        if (!id.isEmpty() && !title.isEmpty() && cardTitles.size()<80) cardTitles.putIfAbsent(id,title);
    }

    private static String extractLockupTitle(byte[] raw,int off,int len) {
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd()) {
                int tag=in.readTag();
                if (tag==0) break;
                int f=WireFormat.getTagFieldNumber(tag), w=WireFormat.getTagWireType(tag);
                if (f==8178 && w==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<=0 || size>len-in.getTotalBytesRead()) return "";
                    int pos=off+in.getTotalBytesRead();
                    CodedInputStream mIn=CodedInputStream.newInstance(raw,pos,size);
                    while (!mIn.isAtEnd()) {
                        int mTag=mIn.readTag();
                        if (mTag==0) break;
                        int mf=WireFormat.getTagFieldNumber(mTag), mw=WireFormat.getTagWireType(mTag);
                        if (mf==1 && mw==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                            int tSize=mIn.readRawVarint32();
                            if (tSize<=0 || tSize>size-mIn.getTotalBytesRead()) return "";
                            int tPos=pos+mIn.getTotalBytesRead();
                            // Title may be an AttributedString (field 1 = content) or direct UTF-8.
                            String nested=readProtoStringField(raw,tPos,tSize,1,160);
                            return !nested.isEmpty()?nested:"";
                        }
                        if (!mIn.skipField(mTag)) break;
                    }
                    return "";
                }
                if (!in.skipField(tag)) break;
            }
        } catch (java.io.IOException ignored) {}
        return "";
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
        var thumbs=new LinkedHashMap<String,String>();
        var cardTitles=new LinkedHashMap<String,String>();
        var cardAuthors=new LinkedHashMap<String,String>();
        JSONObject[] panelHolder={null};
        readPlaylistPanel(raw,0,raw.length,thumbs,cardTitles,cardAuthors,panelHolder);
        JSONObject panel=panelHolder[0];
        if (panel==null) return null;
        try {
            if (!panel.has("playlist_id") && fallbackPlaylistId!=null && fallbackPlaylistId.matches("[A-Za-z0-9_-]{2,128}")) {
                panel.put("playlist_id",fallbackPlaylistId);
                if (fallbackPlaylistId.startsWith("RD")) panel.put("is_mix",true);
            }
            if (!panel.has("selected_video") && AudioSegmentStore.isSafeVideoId(fallbackVideoId))
                panel.put("selected_video",fallbackVideoId);
            JSONArray cards=new JSONArray();
            int rank=0;
            for (var e:thumbs.entrySet()) {
                rank++;
                JSONObject c=new JSONObject().put("id",e.getKey()).put("rank",rank);
                if (!e.getValue().isEmpty()) c.put("thumbnail",e.getValue());
                String title=cardTitles.get(e.getKey());
                if (title!=null && !title.isEmpty()) c.put("title",title);
                String author=cardAuthors.get(e.getKey());
                if (author!=null && !author.isEmpty()) c.put("author",author);
                cards.put(c);
            }
            if (cards.length()>0) panel.put("cards",cards);
            return panel;
        } catch (Exception ignored) { return null; }
    }

    private static void readPlaylistPanel(byte[] raw,int off,int len,
                                          LinkedHashMap<String,String> thumbs,
                                          LinkedHashMap<String,String> cardTitles,
                                          LinkedHashMap<String,String> cardAuthors,
                                          JSONObject[] panelHolder) {
        if (panelHolder[0]!=null) return;
        try {
            var panel=app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.Panel
                    .parseFrom(CodedInputStream.newInstance(raw,off,len));
            if (panel.getItemsCount()==0) return;
            JSONArray panelIds=new JSONArray();
            String selectedVideo="";
            int selectedIdx=-1;
            for (int i=0;i<Math.min(panel.getItemsCount(),64);i++) {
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
                if (thumbs.size()<80) {
                    String prev=thumbs.get(vid);
                    if (prev==null || (prev.isEmpty() && !thumbPath.isEmpty())) thumbs.put(vid,thumbPath);
                }
                String title=protoText(v.hasTitle()?v.getTitle():null,160);
                if (!title.isEmpty() && cardTitles.size()<80) cardTitles.putIfAbsent(vid,title);
                String author=protoText(v.hasShortBylineText()?v.getShortBylineText():null,128);
                if (!author.isEmpty() && cardAuthors.size()<80) cardAuthors.putIfAbsent(vid,author);
            }
            if (panelIds.length()==0) return;
            String pid=panel.getPlaylistId();
            if (!pid.matches("[A-Za-z0-9_-]{2,128}")) pid="";
            String pTitle=ArchiveText.clean(panel.getTitle(),160);
            boolean isMix=pid.startsWith("RD") || pTitle.startsWith("Mix -") || pTitle.startsWith("My Mix");
            JSONObject out=new JSONObject()
                    .put("is_mix",isMix)
                    .put("items",panelIds)
                    .put("main_size",panelIds.length())
                    .put("current_index",selectedIdx>=0?selectedIdx:panel.getSelectedIndex());
            if (!pid.isEmpty()) out.put("playlist_id",pid);
            if (!pTitle.isEmpty()) out.put("title",pTitle);
            if (panel.getVideoCount()>0) out.put("total_count",panel.getVideoCount());
            if (!selectedVideo.isEmpty()) out.put("selected_video",selectedVideo);
            panelHolder[0]=out;
        } catch (Exception ignored) {}
    }

    private static void scanProto(byte[] raw,int off,int len,int depth,int[] budget,boolean allowComments,
                                  LinkedHashMap<String,String> thumbs,LinkedHashMap<String,String> cardTitles,
                                  LinkedHashMap<String,String> cardAuthors,
                                  java.util.LinkedHashSet<String> shelves,java.util.LinkedHashSet<String> chips,
                                  JSONArray comments,JSONObject[] panelHolder) {
        if (depth>24 || budget[0]<=0 || thumbs.size()>=80 || len<=0) return;
        CodedInputStream in=CodedInputStream.newInstance(raw,off,len);
        try {
            while (!in.isAtEnd() && budget[0]>0 && thumbs.size()<80) {
                int tag=in.readTag();
                if (tag==0) break;
                budget[0]--;
                int f=WireFormat.getTagFieldNumber(tag), wire=WireFormat.getTagWireType(tag);
                if (wire==WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int size=in.readRawVarint32();
                    if (size<0 || size>len-in.getTotalBytesRead()) break;
                    int pos=off+in.getTotalBytesRead();
                    in.skipRawBytes(size);
                    if (f==50631000 && size>=16 && size<=512*1024) {
                        readPlaylistPanel(raw,pos,size,thumbs,cardTitles,cardAuthors,panelHolder);
                        continue;
                    } else if (f==8179 && size>=16 && size<=65536) {
                        readLockupViewModel(raw,pos,size,cardTitles);
                    } else if (f==232954548 && size>=16 && size<=65536) {
                        readVideoWithContextModel(raw,pos,size,cardTitles);
                    } else if (f==518308277 && size>=16 && size<=65536) {
                        readShortsLockupViewModel(raw,pos,size,cardTitles);
                    } else if ((f==229393850 || f==315733268) && size>=4 && size<=16384) {
                        readShelfHeader(raw,pos,size,1,shelves);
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
                                        readShelfHeader(raw,pos+hIn.getTotalBytesRead(),hs,1,shelves);
                                    break;
                                }
                                if (!hIn.skipField(ht)) break;
                            }
                        } catch (java.io.IOException ignored) {}
                    } else if (f==2222 && size>=4 && size<=4096) {
                        readLithoChip(raw,pos,size,chips);
                    } else if (allowComments && f==203234692 && size>=4 && size<=16384) {
                        readCommentModel(raw,pos,size,comments);
                    }
                    if (size>=THUMB_PREFIX.length && size<=512 && hasPrefix(raw,pos,size)) {
                        String text=new String(raw,pos,size,StandardCharsets.UTF_8);
                        Matcher m=PUBLIC_THUMB.matcher(text);
                        if (m.matches()) {
                            String prev=thumbs.get(m.group(2));
                            if (prev==null || prev.isEmpty()) thumbs.put(m.group(2),m.group(1));
                        }
                    } else if (size>=4 && size<=512*1024 && depth<24) {
                        scanProto(raw,pos,size,depth+1,budget,allowComments,thumbs,cardTitles,cardAuthors,shelves,chips,comments,panelHolder);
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
