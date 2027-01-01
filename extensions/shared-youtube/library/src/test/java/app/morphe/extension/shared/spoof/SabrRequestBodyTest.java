/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/6439
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.spoof;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.CodedOutputStream;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

import app.morphe.extension.shared.innertube.utils.ProtoFields;
import app.morphe.extension.shared.utils.StreamUtils;

public class SabrRequestBodyTest {
    private static final int OTHER_FIELD = 1;

    private static byte[] streamerContext(byte[] clientInfo, byte[] poToken) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream output = CodedOutputStream.newInstance(bytes);
        output.writeByteArray(SabrRequestBody.STREAMER_CONTEXT_CLIENT_INFO_FIELD, clientInfo);
        output.writeByteArray(SabrRequestBody.STREAMER_CONTEXT_PO_TOKEN_FIELD, poToken);
        output.flush();
        return bytes.toByteArray();
    }

    private static byte[] request(byte[] streamerContext) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream output = CodedOutputStream.newInstance(bytes);
        output.writeInt32(OTHER_FIELD, 42);
        output.writeByteArray(SabrRequestBody.REQUEST_STREAMER_CONTEXT_FIELD, streamerContext);
        output.flush();
        return bytes.toByteArray();
    }

    private static byte[] clientInfo(String clientVersion) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream output = CodedOutputStream.newInstance(bytes);
        output.writeString(SabrRequestBody.CLIENT_INFO_CLIENT_VERSION_FIELD, clientVersion);
        output.flush();
        return bytes.toByteArray();
    }

    @Test
    public void clientIsReplacedInCompressedBody() throws IOException {
        byte[] body = StreamUtils.compressGzip(
                request(streamerContext(clientInfo("app"), "app token".getBytes(StandardCharsets.UTF_8))));
        byte[] newClientInfo = clientInfo("tv");

        byte[] newBody = StreamUtils.compressGzip(
                SabrRequestBody.replaceClientInfo(StreamUtils.decompressIfGzip(body), newClientInfo));

        assertTrue(StreamUtils.isGzip(newBody));
        byte[] newContext = ProtoFields.readBytes(StreamUtils.decompressIfGzip(newBody),
                SabrRequestBody.REQUEST_STREAMER_CONTEXT_FIELD);
        assertArrayEquals(newClientInfo, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_CLIENT_INFO_FIELD));
        assertNull(ProtoFields.readBytes(newContext, SabrRequestBody.STREAMER_CONTEXT_PO_TOKEN_FIELD));
    }

    @Test(expected = IOException.class)
    public void compressedBodyIsNotReadAsMessage() throws IOException {
        byte[] body = StreamUtils.compressGzip(request(streamerContext(clientInfo("app"), new byte[]{1})));
        SabrRequestBody.replaceClientInfo(body, clientInfo("tv"));
    }

    private static byte[] validToken(int fill) {
        byte[] token = new byte[128];
        Arrays.fill(token, (byte) fill);
        return token;
    }

    @Test
    public void androidClientInfoContainsExpectedFields() throws IOException {
        byte[] info = SabrRequestBody.buildAndroidClientInfo(ClientType.ANDROID_SABR, Locale.US);

        assertEquals(ClientType.ANDROID_SABR.id,
                ProtoFields.readVarint(info, SabrRequestBody.CLIENT_INFO_CLIENT_NAME_FIELD, -1));
        assertEquals(ClientType.ANDROID_SABR.getClientVersion(),
                ProtoFields.readString(info, SabrRequestBody.CLIENT_INFO_CLIENT_VERSION_FIELD));
        assertEquals(ClientType.ANDROID_SABR.getOsName(),
                ProtoFields.readString(info, SabrRequestBody.CLIENT_INFO_OS_NAME_FIELD));
        assertEquals("en", ProtoFields.readString(info, SabrRequestBody.CLIENT_INFO_HL_FIELD));
        assertEquals("US", ProtoFields.readString(info, SabrRequestBody.CLIENT_INFO_GL_FIELD));
    }

    @Test
    public void replaceClientInfoKeepingPoTokenPreservesValidToken() throws IOException {
        byte[] existingToken = validToken(7);
        byte[] fallbackToken = validToken(9);
        byte[] body = request(streamerContext(clientInfo("music"), existingToken));
        byte[] newClientInfo = clientInfo("yt");

        byte[] newBody = SabrRequestBody.replaceClientInfoKeepingPoToken(body, newClientInfo, fallbackToken);

        byte[] newContext = ProtoFields.readBytes(newBody, SabrRequestBody.REQUEST_STREAMER_CONTEXT_FIELD);
        assertArrayEquals(newClientInfo, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_CLIENT_INFO_FIELD));
        assertArrayEquals(existingToken, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_PO_TOKEN_FIELD));
    }

    @Test
    public void replaceClientInfoKeepingPoTokenInjectsFallbackForPlaceholder() throws IOException {
        byte[] placeholder = new byte[8];
        byte[] fallbackToken = validToken(5);
        byte[] body = request(streamerContext(clientInfo("music"), placeholder));
        byte[] newClientInfo = clientInfo("yt");

        byte[] newBody = SabrRequestBody.replaceClientInfoKeepingPoToken(body, newClientInfo, fallbackToken);

        byte[] newContext = ProtoFields.readBytes(newBody, SabrRequestBody.REQUEST_STREAMER_CONTEXT_FIELD);
        assertArrayEquals(newClientInfo, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_CLIENT_INFO_FIELD));
        assertArrayEquals(fallbackToken, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_PO_TOKEN_FIELD));
    }

    @Test
    public void ensurePoTokenInjectsFallbackWhenMissingOrPlaceholder() throws IOException {
        byte[] fallbackToken = validToken(3);
        byte[] originalClientInfo = clientInfo("music");
        byte[] bodyWithPlaceholder = request(streamerContext(originalClientInfo, new byte[8]));

        byte[] updated = SabrRequestBody.ensurePoToken(bodyWithPlaceholder, fallbackToken);
        assertNotNull(updated);
        byte[] newContext = ProtoFields.readBytes(updated, SabrRequestBody.REQUEST_STREAMER_CONTEXT_FIELD);
        assertArrayEquals(originalClientInfo, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_CLIENT_INFO_FIELD));
        assertArrayEquals(fallbackToken, ProtoFields.readBytes(newContext,
                SabrRequestBody.STREAMER_CONTEXT_PO_TOKEN_FIELD));

        // Already valid token should not be rewritten.
        byte[] bodyWithValid = request(streamerContext(originalClientInfo, validToken(4)));
        assertNull(SabrRequestBody.ensurePoToken(bodyWithValid, fallbackToken));
    }
}
