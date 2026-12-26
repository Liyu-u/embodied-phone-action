package lab.motion;

import java.net.ServerSocket;
import java.net.Socket;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PipelineTest {
    @Test(timeout=5000) public void stopCanArriveBeforeEitherPoseAck() throws Exception {
        exercise(true,false);
    }
    @Test(timeout=5000) public void unverifiedStopLocksAfterCancellation() throws Exception {
        exercise(false,false);
    }
    @Test(timeout=5000) public void wrongStopSessionLocksAfterCancellation() throws Exception {
        exercise(true,true);
    }

    private void exercise(boolean verified,boolean wrongSession) throws Exception {
        String sid="0123456789abcdef0123456789abcdef";
        CountDownLatch two=new CountDownLatch(2), release=new CountDownLatch(1);
        AtomicInteger stops=new AtomicInteger();
        AtomicReference<String> reason=new AtomicReference<>();
        AtomicLong now=new AtomicLong(1000000000L);
        ExecutorService pool=Executors.newCachedThreadPool();
        ServerSocket server=new ServerSocket();
        server.bind(new InetSocketAddress("127.0.0.1",0));
        pool.submit(()->{
            for(int i=0;i<4;i++) {
                Socket socket=server.accept();
                pool.execute(()->{
            try (Socket conn=socket) {
                BufferedReader in=new BufferedReader(new InputStreamReader(conn.getInputStream(),StandardCharsets.UTF_8));
                int n=0;
                for(String line; !(line=in.readLine()).isEmpty();)
                    if(line.toLowerCase().startsWith("content-length:")) n=Integer.parseInt(line.split(":")[1].trim());
                char[] body=new char[n];
                for(int pos=0;pos<n;) {
                    int k=in.read(body,pos,n-pos);
                    if(k<0) throw new EOFException();
                    pos+=k;
                }
                JSONObject req=new JSONObject(new String(body));
                String event=req.getString("event");
                JSONObject ack=new JSONObject().put("status","ack").put("session",sid)
                        .put("seq",req.optInt("seq")).put("state","WAITING")
                        .put("source","virtual").put("pose_window",8).put("verify_stop",true);
                if (event.equals("pose")) {
                    two.countDown();
                    release.await(1,TimeUnit.SECONDS);
                    ack.put("state","TRACKING");
                } else if (event.equals("stop")) {
                    stops.incrementAndGet();
                    ack.put("status","stopped").put("reason","STOP").put("stop_verified",verified);
                    if (wrongSession) ack.put("session","wrong");
                }
                byte[] data=ack.toString().getBytes(StandardCharsets.UTF_8);
                OutputStream out=conn.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: "+data.length+"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(data);
            } catch(Exception ex) { if (!server.isClosed()) throw new RuntimeException(ex); }
                });
            }
            return null;
        });
        try {
            float[] q={1,0,0,0};
            PreviewHttp http=new PreviewHttp(null,server.getLocalPort());
            http.gate=new StopGate(false,"",(pending,source)->{});
            http.clock=now::get;
            LivePreview gesture=new LivePreview(http,(g,n,s)->reason.set(s),now::get,now.get(),q);
            Future<?> f=pool.submit(gesture);
            long until=System.nanoTime()+500000000;
            while(two.getCount()==2 && System.nanoTime()<until) Thread.sleep(1);
            gesture.offer(now.addAndGet(21000000),q);
            assertTrue(two.await(100,TimeUnit.MILLISECONDS));
            gesture.cancel("STOP");
            f.get(120,TimeUnit.MILLISECONDS);
            assertEquals(verified && !wrongSession ? "STOP" : "停止未确认",reason.get());
            assertEquals(!verified || wrongSession,http.gate.locked());
            assertEquals(1,stops.get());
            assertFalse(gesture.trackingAt(now.get()));
        } finally {
            release.countDown();
            server.close();
            pool.shutdownNow();
        }
    }
}
