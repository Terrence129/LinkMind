package com.linkmind.channel.wechat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.BiConsumer;

@Component
final class WechatClient {
    private final String base;
    private final String key;
    private final ObjectMapper json;

    WechatClient(@Value("${linkmind.wechat.port}") int port, @Value("${linkmind.wechat.key}") String key,
                 ObjectMapper json) {
        this.base = "http://127.0.0.1:" + port + "/v1/accounts";
        this.key = key.strip();
        this.json = json;
    }

    boolean configured() {
        return !key.isEmpty();
    }

    JsonNode accounts() {
        return request("", null, null);
    }

    JsonNode read(String account, String path) {
        return request("/" + segment(account) + path, null, null);
    }

    com.linkmind.channel.ChannelEndpoint.Picture avatar(String account, String subject) {
        return image("/" + segment(account) + "/avatars/" + segment(subject), 1024 * 1024);
    }

    com.linkmind.channel.ChannelEndpoint.Picture sticker(String account, String asset) {
        return image("/" + segment(account) + "/media/" + segment(asset) + "/content", 8 * 1024 * 1024);
    }

    private com.linkmind.channel.ChannelEndpoint.Picture image(String path, int limit) {
        var request = open(path, "image/*");
        try (var stream = response(request)) {
            String type = request.getContentType().split(";", 2)[0].strip();
            if (!java.util.Set.of("image/jpeg", "image/png", "image/webp", "image/gif").contains(type)) {
                throw new Unavailable(415);
            }
            byte[] bytes = stream.readNBytes(limit + 1);
            if (bytes.length == 0 || bytes.length > limit) throw new Unavailable(413);
            return new com.linkmind.channel.ChannelEndpoint.Picture(type, bytes);
        } catch (IOException unavailable) {
            throw new Unavailable(0);
        } finally {
            request.disconnect();
        }
    }

    byte[] audio(String account,String id) {
        var request=open("/"+segment(account)+"/media/"+segment(id)+"/content","audio/wav");
        try (var stream=response(request)) {
            int limit=com.linkmind.voice.Wave.MAX_BYTES;
            var data=stream.readNBytes(limit+1);
            if (data.length>limit || data.length==0) throw new IllegalArgumentException();
            return data;
        } catch (IOException unavailable) { throw new Unavailable(0); }
        finally { request.disconnect(); }
    }

    String textAsset(String account,String id,int offset) {
        var response=open("/"+segment(account)+"/media/"+segment(id)+"/content","text/plain");
        try (var reader=new InputStreamReader(response(response),StandardCharsets.UTF_8)) {
            var buffer=new char[4096];
            while (offset>0) {
                int n=reader.read(buffer,0,Math.min(offset,buffer.length));
                if (n<0) return "";
                offset-=n;
            }
            int size=0;
            while (size<buffer.length) {
                int n=reader.read(buffer,size,buffer.length-size);
                if (n<0) break;
                size+=n;
            }
            if (size>0 && Character.isHighSurrogate(buffer[size-1])) size--;
            return new String(buffer,0,size);
        } catch (IOException failure) {
            throw new Unavailable(0);
        } finally { response.disconnect(); }
    }

    JsonNode upload(String account, String filename, String type, org.springframework.web.multipart.MultipartFile file) {
        return upload(account,filename,type,file.getSize(),file::getInputStream);
    }

    JsonNode upload(String account,byte[] bytes) {
        return upload(account,"reply.wav","audio/wav",bytes.length,()->new java.io.ByteArrayInputStream(bytes));
    }

    private interface Source { InputStream open() throws IOException; }

    private JsonNode upload(String account,String filename,String type,long size,Source file) {
        String boundary="linkmind-"+java.util.UUID.randomUUID();
        byte[] header=("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+filename
                +"\"\r\nContent-Type: "+type+"\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail=("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8);
        var connection=open("/"+segment(account)+"/uploads","application/json");
        try {
            connection.setReadTimeout(30000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type","multipart/form-data; boundary="+boundary);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(header.length+size+tail.length);
            var hash=java.security.MessageDigest.getInstance("SHA-256");
            try (var in=new java.security.DigestInputStream(file.open(),hash);
                 var out=connection.getOutputStream()) {
                out.write(header);
                in.transferTo(out);
                out.write(tail);
            }
            try (var response=response(connection)) {
                JsonNode result=json.readTree(response);
                if (result.path("byteLength").asLong(-1)!=size
                        || !filename.equals(result.path("name").asString(""))
                        || !java.util.HexFormat.of().formatHex(hash.digest()).equals(result.path("sha256").asString(""))
                        || result.path("id").asString("").isBlank()) throw new Unavailable(0);
                return result;
            }
        } catch (IOException | java.security.NoSuchAlgorithmException failure) {
            throw new Unavailable(0);
        } finally {
            connection.disconnect();
        }
    }

    long newest(String account) {
        return Long.parseLong(read(account, "/events?newest=true&limit=1").path("nextCursor").asString());
    }

    JsonNode submit(String account,WechatDispatch.Request request,String operation) {
        return request("/"+segment(account)+request.path(),json.writeValueAsBytes(request.body()),operation);
    }

    JsonNode send(String account, String target, String text, String operation) {
        return request("/" + segment(account) + "/sends",
                json.writeValueAsBytes(Map.of("threadId", target, "text", text)), operation);
    }

    void stream(String account, long cursor, BiConsumer<Long,JsonNode> accept, Runnable heartbeat) {
        HttpURLConnection connection = open("/" + segment(account) + "/events/stream?after=" + cursor, "text/event-stream");
        connection.setReadTimeout(23000);
        try (var body = response(connection);
             var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            var data = new StringBuilder();
            boolean error = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line.substring(5).stripLeading());
                } else if (line.equals("event: error")) {
                    error = true;
                } else if (line.isEmpty()) {
                    heartbeat.run();
                    if (!data.isEmpty()) {
                        JsonNode event = json.readTree(data.toString());
                        if (error) throw new Unavailable(410);
                        long next=Long.parseLong(WechatMessage.field(event,"cursor"));
                        if (next>cursor) {
                            // Media updates can coalesce. Confirm a gap against the ordered log.
                            if (next!=cursor+1) {
                                var first=read(account,"/events?after="+cursor+"&limit=1").path("items").path(0);
                                if (!event.equals(first)) throw new Unavailable(0);
                            }
                            accept.accept(cursor,event);
                            cursor=next;
                        }
                    }
                    data.setLength(0);
                    error = false;
                }
            }
        } catch (IOException failure) {
            throw new Unavailable(0);
        } finally {
            connection.disconnect();
        }
    }

    private JsonNode request(String path, byte[] payload, String operation) {
        HttpURLConnection connection = open(path, "application/json");
        try {
            if (payload != null) {
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                if (operation!=null) connection.setRequestProperty("Idempotency-Key", operation);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                try (var body = connection.getOutputStream()) {
                    body.write(payload);
                }
            }
            try (var body = response(connection)) {
                return json.readTree(body);
            }
        } catch (IOException failure) {
            throw new Unavailable(0);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String path, String accept) {
        try {
            var connection = (HttpURLConnection) URI.create(base + path).toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3500);
            connection.setRequestProperty("Accept", accept);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            return connection;
        } catch (IOException failure) {
            throw new Unavailable(0);
        }
    }

    private static InputStream response(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status >= 200 && status < 300) return connection.getInputStream();
        throw new Unavailable(status);
    }

    static String segment(String text) {
        if (".".equals(text) || "..".equals(text)) throw new IllegalArgumentException("INVALID_REFERENCE");
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static final class Unavailable extends RuntimeException {
        final int status;

        Unavailable(int status) {
            super("Agent WeChat request unavailable (" + status + ")");
            this.status = status;
        }
    }
}
