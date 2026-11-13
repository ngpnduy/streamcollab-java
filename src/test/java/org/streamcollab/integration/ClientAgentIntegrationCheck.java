package org.streamcollab.integration;

import org.streamcollab.client.app.*;
import org.streamcollab.client.connection.*;
import org.streamcollab.client.httpbridge.MiniJson;
import org.streamcollab.shared.models.*;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.security.*;
import org.streamcollab.shared.transport.*;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import static org.streamcollab.shared.models.AppMessage.MessageType.*;

/** Scripted TEST server only: TLS frames distribute test keys/endpoints, not Member 2's login/HMAC protocol.
 * Application chat and recipient receipts actually traverse encrypted reliable localhost UDP.
 */
public final class ClientAgentIntegrationCheck {
    private static int checks;
    private static final ConcurrentLinkedQueue<SecureUdpBinding> bindings = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Throwable> uncaught = new ConcurrentLinkedQueue<>();
    static void check(boolean ok, String reason) { checks++; if (!ok) throw new AssertionError(reason); }
    static void await(BooleanSupplier ready, String reason) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!ready.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
        check(ready.getAsBoolean(), reason);
    }
    static SSLContext context(String path, String password) throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        try (var input = new FileInputStream(path)) { store.load(input, password.toCharArray()); }
        var key = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); key.init(store, password.toCharArray());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); trust.init(store);
        var context = SSLContext.getInstance("TLS"); context.init(key.getKeyManagers(), trust.getTrustManagers(), null); return context;
    }
    static byte[] frame(Object value) { return MiniJson.encode(value).getBytes(StandardCharsets.UTF_8); }
    static TransportFeedback feedback() { return (now, inFlight) -> (int)Math.max(0, 65536 - inFlight); }

    private static final class FixtureIdentity implements ClientSessionProvider.Identity {
        final String user, id; final int wire, port; final byte[] secret; final DatagramSocket socket;
        boolean transferred;
        FixtureIdentity(String user, int wire, int port, byte[] secret, DatagramSocket socket) {
            this.user=user; this.wire=wire; id="fixture-"+wire; this.port=port; this.secret=secret; this.socket=socket;
        }
        public String userId() { return user; }
        public String sessionId() { return id; }
        public void close() { Arrays.fill(secret,(byte)0); if (!transferred) socket.close(); }
    }
    private static final class Provider implements ClientSessionProvider {
        final AtomicInteger chatAcks = new AtomicInteger();
        final ConcurrentLinkedQueue<String> sessions = new ConcurrentLinkedQueue<>();
        public FixtureIdentity authenticate(ServerEndpoint endpoint, VerifiedControlChannel channel, LoginCredentials credentials) throws Exception {
            var socket = new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
            try {
                // No real account/password authentication; this schema is confined to the test source.
                TcpFrames.write(channel.output(), frame(Map.of("fixture_user",credentials.username(),"fixture_port",socket.getLocalPort())));
                var body=MiniJson.object(new String(TcpFrames.read(channel.input()),StandardCharsets.UTF_8));
                var identity=new FixtureIdentity(credentials.username(),((Long)body.get("fixture_session")).intValue(),
                    ((Long)body.get("fixture_port")).intValue(),Base64.getDecoder().decode((String)body.get("fixture_secret")),socket);
                sessions.add(identity.sessionId());
                return identity;
            } catch (Exception failure) { socket.close(); throw failure; }
        }
        public Binding bind(ServerEndpoint endpoint, VerifiedControlChannel channel, ClientSessionProvider.Identity authenticated) throws Exception {
            var identity=(FixtureIdentity)authenticated;
            var bound=SecureUdpBinding.fromVerifiedEndpoint("server",identity.socket,
                new InetSocketAddress("127.0.0.1",identity.port),identity.wire,identity.id,identity.secret,PeerRole.CLIENT,feedback());
            bindings.add(bound);
            identity.transferred=true;
            ReliableTransport underlying=bound.transport();
            return new Binding() {
                public String peerId() { return "server"; }
                public ReliableTransport transport() { return new ReliableTransport() {
                    public CompletionStage<Integer> openStream(String p,StreamPurpose s) { return underlying.openStream(p,s); }
                    public CompletionStage<SendReceipt> send(String p,int s,String id,byte[] b,Instant d) {
                        return underlying.send(p,s,id,b,d).whenComplete((r,e)->{if(e==null && id.startsWith("msg-"))chatAcks.incrementAndGet();});
                    }
                    public CompletionStage<TransportEvent> receive() { return underlying.receive(); }
                    public CompletionStage<Void> closeStream(String p,int s) { return underlying.closeStream(p,s); }
                    public CompletionStage<Void> closePeer(String p,String r) { return underlying.closePeer(p,r); }
                }; }
                public void close() { bound.close(); }
            };
        }
    }

    private static final class Server implements AutoCloseable {
        final SSLServerSocket listener;
        final ConcurrentHashMap<String,Peer> peers=new ConcurrentHashMap<>();
        final ConcurrentHashMap<String,String> senders=new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Runnable> deferred=new ConcurrentLinkedQueue<>();
        final AtomicInteger ids=new AtomicInteger(), receipts=new AtomicInteger();
        final AtomicLong revision=new AtomicLong();
        volatile boolean deferAcceptance, closed;
        Server(SSLContext tls) throws Exception {
            listener=(SSLServerSocket)tls.getServerSocketFactory().createServerSocket(0,16,InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(()->{
                while(!closed) try {
                    var socket=(SSLSocket)listener.accept(); socket.setSoTimeout(5000);
                    Thread.ofVirtual().start(()->serve(socket));
                } catch(IOException failure) { if(!closed)throw new RuntimeException(failure); }
            });
        }
        void serve(SSLSocket socket) {
            Peer peer=null;
            try(socket) {
                socket.startHandshake();
                var request=MiniJson.object(new String(TcpFrames.read(socket.getInputStream()),StandardCharsets.UTF_8));
                String user=(String)request.get("fixture_user"); int remote=((Long)request.get("fixture_port")).intValue();
                int session=ids.incrementAndGet(); byte[] secret=UdpSessionCrypto.newSessionSecret();
                var udp=new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
                try {
                    var binding=SecureUdpBinding.fromVerifiedEndpoint(user,udp,new InetSocketAddress("127.0.0.1",remote),session,
                        "fixture-"+session,secret,PeerRole.SERVER,feedback());
                    bindings.add(binding);
                    peer=new Peer(user,binding,socket); peers.put(user,peer);
                    TcpFrames.write(socket.getOutputStream(),frame(Map.of("fixture_session",session,"fixture_port",udp.getLocalPort(),
                        "fixture_secret",Base64.getEncoder().encodeToString(secret))));
                } finally { Arrays.fill(secret,(byte)0); }
                var running=peer;
                Thread.ofVirtual().start(running::run);
                socket.setSoTimeout(0);
                socket.getInputStream().read(); // EOF when agent destroys the TLS session.
            } catch(Exception ignored) { /* fixture teardown and deliberately rejected TLS */ }
            finally { if(peer!=null)peer.close(); }
        }
        void presence() {
            long rev=revision.incrementAndGet();
            var users=peers.keySet().stream().sorted().map(u->new UserSummary(u,u,"ONLINE")).toList();
            peers.values().forEach(peer->{if(peer.control>0)peer.send(peer.control,new AppMessage(PRESENCE_UPDATE,null,new PresenceUpdateBody(rev,users)));});
        }
        final class Peer implements AutoCloseable {
            final String user; final SecureUdpBinding binding; final SSLSocket tls;
            volatile int control,chat;
            Peer(String user,SecureUdpBinding binding,SSLSocket tls) { this.user=user;this.binding=binding;this.tls=tls; }
            void run() {
                try {
                    control=binding.transport().openStream(user,ReliableTransport.StreamPurpose.CONTROL).toCompletableFuture().get(5,TimeUnit.SECONDS);
                    chat=binding.transport().openStream(user,ReliableTransport.StreamPurpose.CHAT).toCompletableFuture().get(5,TimeUnit.SECONDS);
                    presence();
                    while(!closed) {
                        var event=binding.transport().receive().toCompletableFuture().get();
                        if(!(event instanceof TransportEvent.MessageReceived received))continue;
                        var message=MessageCodec.decodeMessage(received.payload());
                        switch(message.type()) {
                            case HEARTBEAT -> send(control,message);
                            case CHAT_SEND -> {
                                var body=(ChatSendBody)message.body();
                                Runnable application=()->{
                                    send(control,new AppMessage(CHAT_RECEIPT,null,new ChatReceiptBody(body.messageId(),null,ReceiptStatus.ACCEPTED_BY_SERVER)));
                                    var deliver=new AppMessage(CHAT_DELIVER,null,new ChatDeliverBody(body.messageId(),user,body.text(),System.currentTimeMillis(),body.target()));
                                    if(body.target().kind()==TargetKind.DIRECT) {
                                        var recipient=peers.get(body.target().userId());
                                        if(recipient!=null) {senders.put(body.messageId(),user);recipient.send(recipient.chat,deliver);}
                                    } else peers.values().stream().filter(p->p!=this).forEach(p->p.send(p.chat,deliver));
                                };
                                if(deferAcceptance)deferred.add(application);else application.run();
                            }
                            case CHAT_RECEIPT -> {
                                var body=(ChatReceiptBody)message.body();
                                if(!user.equals(body.recipientId()) || body.status()!=ReceiptStatus.DELIVERED_TO_RECIPIENT)throw new AssertionError("Forged recipient receipt");
                                var sender=peers.get(senders.get(body.messageId()));
                                if(sender!=null) {receipts.incrementAndGet();sender.send(sender.control,message);}
                            }
                            default -> throw new AssertionError("Unexpected fixture message");
                        }
                    }
                } catch(Exception ignored) { /* teardown / test disconnect */ }
                finally { close(); }
            }
            void send(int stream,AppMessage message) {
                binding.transport().send(user,stream,"fixture-"+UUID.randomUUID(),MessageCodec.encodeMessage(message),Instant.now().plusSeconds(5));
            }
            public void close() { peers.remove(user,this);binding.close();try{tls.close();}catch(IOException ignored){} }
        }
        public void close() throws Exception {closed=true;listener.close();for(var peer:peers.values())peer.close();}
    }

    static HttpClient http;
    static HttpResponse<String> request(ClientAgent agent,String path,Object body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+agent.port()+path)).timeout(Duration.ofSeconds(5))
            .header("X-Agent-Token",agent.tokenForTrustedLauncher());
        if(body!=null)builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(MiniJson.encode(body)));
        return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
    }
    static Map<String,Object> data(ClientAgent agent) {
        try {return MiniJson.obj(MiniJson.object(request(agent,"/api/state",null).body()).get("data"));}
        catch(Exception failure){throw new RuntimeException(failure);}
    }
    static List<Map<String,Object>> records(ClientAgent agent,String key) {
        return ((List<?>)data(agent).get(key)).stream().map(MiniJson::obj).toList();
    }
    static String status(ClientAgent agent,String id) {
        return records(agent,"recent_outbound").stream().filter(r->id.equals(r.get("message_id"))).map(r->(String)r.get("status")).findFirst().orElse("");
    }
    static void login(ClientAgent agent,Server server,String user) throws Exception {
        check(request(agent,"/api/login",Map.of("server_host","localhost","server_tcp_port",server.listener.getLocalPort(),"username",user,"password","fixture-only")).statusCode()==202,"login admitted");
        await(()->"ONLINE".equals(data(agent).get("connection_state")),"verified TLS + fixture binding ONLINE");
    }
    public static void main(String[] args) throws Exception {
        var previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.add(failure));
        try {
        var tls=context(args[0],args[1]);
        var connector=new TlsControlChannelFactory(tls,Duration.ofSeconds(3),Duration.ofSeconds(3));
        var provider=new Provider();
        try(var client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            var server=new Server(tls);
            var alice=new ClientAgent(provider,connector,0,Duration.ofMillis(200),Duration.ofSeconds(2));
            var bob=new ClientAgent(provider,connector,0,Duration.ofMillis(200),Duration.ofSeconds(2));
            var missing=new ClientAgent(null,connector,0,Duration.ofSeconds(5),Duration.ofSeconds(15))) {
            http=client;
            check(request(missing,"/api/login",Map.of("server_host","localhost","server_tcp_port",9000,"username","x","password","x")).statusCode()==503,"no provider never fakes login");
            check("DISCONNECTED".equals(data(missing).get("connection_state")),"no provider remains disconnected");
            login(alice,server,"alice");login(bob,server,"bob");
            await(()->Boolean.TRUE.equals(data(alice).get("presence_available")),"presence arrives through authenticated control stream");
            server.deferAcceptance=true;
            var global=Map.of("request_id","global-1","target",Map.of("kind","GLOBAL"),"text","global over encrypted UDP");
            var sent=request(alice,"/api/messages",global);
            check(sent.statusCode()==202,"global admission");
            String globalId=(String)MiniJson.obj(MiniJson.object(sent.body()).get("data")).get("message_id");
            await(()->provider.chatAcks.get()>0,"real transport ACK observed");
            check("PENDING".equals(status(alice,globalId)),"transport ACK does not become application acceptance");
            server.deferAcceptance=false;
            Runnable pending;while((pending=server.deferred.poll())!=null)pending.run();
            await(()->"ACCEPTED_BY_SERVER".equals(status(alice,globalId)),"explicit server application receipt");
            await(()->records(bob,"recent_received").size()==1,"global delivered");
            check("GLOBAL".equals(records(bob,"recent_received").getFirst().get("conversation_kind")),"global routing metadata");
            check(server.receipts.get()==0,"global does not emit recipient receipt");
            var direct=Map.of("request_id","direct-1","target",Map.of("kind","DIRECT","user_id","bob"),"text","direct over encrypted UDP");
            var directReply=request(alice,"/api/messages",direct);
            String directId=(String)MiniJson.obj(MiniJson.object(directReply.body()).get("data")).get("message_id");
            await(()->"DELIVERED_TO_RECIPIENT".equals(status(alice,directId)),"recipient receipt relayed after destination admission");
            check(server.receipts.get()>0,"recipient actually sent a receipt");
            var received=records(bob,"recent_received").stream().filter(r->directId.equals(r.get("message_id"))).findFirst().orElseThrow();
            check("DIRECT".equals(received.get("conversation_kind")) && "alice".equals(received.get("conversation_peer_id")),"direct routed to sender conversation");
            check(request(alice,"/api/messages",direct).body().equals(directReply.body()),"command dedup preserves logical ID");
            check(records(bob,"recent_received").size()==2,"no duplicate application delivery");
            check(request(bob,"/api/uploads",Map.of()).statusCode()==415,"file upload requires raw binary framing");
            long revision=((Number)data(bob).get("presence_revision")).longValue();
            String presenceCursor=(String)data(bob).get("cursor");
            server.peers.get("bob").send(server.peers.get("bob").control,new AppMessage(PRESENCE_UPDATE,null,new PresenceUpdateBody(0,List.of())));
            long freshRevision=server.revision.incrementAndGet();
            check(freshRevision>revision,"fresh presence revision");
            server.peers.get("bob").send(server.peers.get("bob").control,new AppMessage(PRESENCE_UPDATE,null,
                new PresenceUpdateBody(freshRevision,List.of(new UserSummary("bob","Bob","ONLINE")))));
            await(()->((Number)data(bob).get("presence_revision")).longValue()==freshRevision,"ordered presence updates consumed");
            var presenceEvents=MiniJson.obj(MiniJson.object(request(bob,"/api/events?after="+presenceCursor,null).body()).get("data"));
            check(((List<?>)presenceEvents.get("events")).stream().map(MiniJson::obj)
                .filter(e->"PRESENCE_CHANGED".equals(e.get("type"))).count()==1,"old presence revision never emits UI event");
            server.deferAcceptance=true;
            var pendingReply=request(bob,"/api/messages",Map.of("request_id","pending-before-loss","target",Map.of("kind","GLOBAL"),"text","must not replay"));
            String pendingId=(String)MiniJson.obj(MiniJson.object(pendingReply.body()).get("data")).get("message_id");
            await(()->!server.deferred.isEmpty(),"pending command reached test server without application receipt");
            check("PENDING".equals(status(bob,pendingId)),"pending command remains observable");
            int before=provider.sessions.size();
            server.peers.get("bob").close();
            await(()->"RECONNECTING".equals(data(bob).get("connection_state")),"heartbeat detects lost session");
            check(!Boolean.TRUE.equals(data(bob).get("presence_available")),"presence invalidated on loss");
            check("FAILED".equals(status(bob,pendingId)),"session loss fails outstanding chat");
            server.deferAcceptance=false;server.deferred.clear();
            int acknowledgementsBeforeReconnect=provider.chatAcks.get();
            login(bob,server,"bob");
            check(provider.sessions.size()==before+1 && new HashSet<>(provider.sessions).size()==provider.sessions.size(),"reconnect obtains fresh session/key context");
            check(records(bob,"recent_outbound").size()==1 && "FAILED".equals(status(bob,pendingId)),"no automatic replay on reconnect");
            check(provider.chatAcks.get()==acknowledgementsBeforeReconnect,"reconnect did not submit old commands to transport");
            await(()->server.peers.get("bob")!=null && server.peers.get("bob").chat>0,"reconnected server chat stream ready");
            var evil=new AppMessage(CHAT_DELIVER,null,new ChatDeliverBody("wrong-recipient","alice","not for bob",System.currentTimeMillis(),new Target(TargetKind.DIRECT,"other")));
            var target=server.peers.get("bob");target.send(target.chat,evil);
            await(()->"RECONNECTING".equals(data(bob).get("connection_state")),"wrong-recipient delivery fails session");
            check(records(bob,"recent_received").stream().noneMatch(r->"wrong-recipient".equals(r.get("message_id"))),"misrouted text not exposed");
            check(request(alice,"/api/logout",Map.of()).statusCode()==200,"logout");
            check("DISCONNECTED".equals(data(alice).get("connection_state")),"logout closes active context");
            login(alice,server,"charlie");
            check(records(alice,"recent_outbound").isEmpty() && records(alice,"recent_received").isEmpty(),"switching account clears previous chat history");
        }
        for (var binding : bindings) binding.termination().toCompletableFuture().get(5,TimeUnit.SECONDS);
        if (!uncaught.isEmpty()) throw new AssertionError("Uncaught background failure during integration/teardown", uncaught.peek());
        System.out.println("PASS: "+checks+" Client Agent integration assertions (real TLS/encrypted UDP, scripted TEST server; no Member 2 production protocol)");
        System.out.println("PASS: all UDP bindings terminated; no uncaught background exception");
        } finally { Thread.setDefaultUncaughtExceptionHandler(previousHandler); }
    }
}
