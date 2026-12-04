package skitrak.server;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.*;
import skitrak.common.Env;

/** Fixed upstream only: callers cannot select a host or reach consumer admin endpoints. */
@WebServlet("/analytics/metrics")
public final class PersistedQueryProxy extends HttpServlet {
  private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  @Override protected void doGet(HttpServletRequest req,HttpServletResponse res)throws IOException {forward(req,res);}
  static void forward(HttpServletRequest req,HttpServletResponse res)throws IOException {
    String path=req.getRequestURI().substring(req.getContextPath().length());
    if(!path.matches("/skiers/[1-9][0-9]{0,9}/stats") && !"/analytics/metrics".equals(path)){res.sendError(404);return;}
    res.setHeader("X-Server-Id",ServerRuntime.get().serverId);res.setHeader("Cache-Control","no-store");
    res.setContentType("application/json");res.setCharacterEncoding("UTF-8");
    String query=req.getQueryString();
    if(query!=null&&query.length()>2048){res.setStatus(414);res.getWriter().write("{\"error\":\"Query too long\"}");return;}
    try {
      URI target=URI.create(Env.get("CONSUMER_URL","http://localhost:8081")+path+(query==null?"":"?"+query));
      HttpResponse<String> response=CLIENT.send(HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(15)).GET().build(),HttpResponse.BodyHandlers.ofString());
      res.setStatus(response.statusCode());response.headers().firstValue("Retry-After").ifPresent(v->res.setHeader("Retry-After",v));res.getWriter().write(response.body());
    } catch(InterruptedException e){Thread.currentThread().interrupt();unavailable(res);}catch(IOException|IllegalArgumentException e){unavailable(res);}
  }
  private static void unavailable(HttpServletResponse res)throws IOException {res.setStatus(503);res.setHeader("Retry-After","1");res.getWriter().write("{\"error\":\"Persisted stats unavailable\"}");}
}
