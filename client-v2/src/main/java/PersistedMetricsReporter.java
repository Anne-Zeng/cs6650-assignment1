import com.google.gson.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;

/** Opt-in A3 evidence: calls the public Metrics API and verifies the persisted event delta. */
final class PersistedMetricsReporter {
  private final String base;private final Path output;private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private long before;
  PersistedMetricsReporter(String base,Path output){this.base=base.replaceAll("/+$","");this.output=output;}
  void begin()throws Exception {JsonObject data=fetch();before=count(data);save("database-before.json",data);}
  void finish(long expected)throws Exception {
    JsonObject data=fetch();save("analytics-results.json",data);
    if (data.has("yesterdayByResort")) {
      JsonObject daily = data.getAsJsonObject("yesterdayByResort");
      System.out.printf("Resort lift scans and cumulative vertical for %s UTC (last updated %s)%n",
          daily.get("date").getAsString(), daily.get("lastUpdatedAt").getAsString());
      JsonArray resorts = daily.getAsJsonArray("resorts");
      if (resorts.size() == 0) System.out.println("No resort scans in this snapshot.");
      for (JsonElement item : resorts) {
        JsonObject resort = item.getAsJsonObject();
        System.out.printf("Resort %d: %,d lift scans, %,d m cumulative vertical%n",
            resort.get("resort_id").getAsInt(), resort.get("swipes").getAsLong(), resort.get("vertical").getAsLong());
      }
    }
    System.out.println("\n--- Assignment 3 persisted core and analytics query results ---");
    System.out.println(new GsonBuilder().setPrettyPrinting().create().toJson(data));
    if(count(data)-before!=expected)throw new IllegalStateException("Persisted event delta differs from successful swipes: "+(count(data)-before)+" != "+expected);
  }
  private JsonObject fetch()throws Exception {
    HttpResponse<String> r=http.send(HttpRequest.newBuilder(URI.create(base+"/analytics/metrics")).timeout(Duration.ofSeconds(30)).GET().build(),HttpResponse.BodyHandlers.ofString());
    if(r.statusCode()!=200)throw new IllegalStateException("A3 Metrics API HTTP "+r.statusCode());
    return JsonParser.parseString(r.body()).getAsJsonObject();
  }
  private static long count(JsonObject j){return j.getAsJsonObject("persistedEvents").get("count").getAsLong();}
  private void save(String name,JsonObject j)throws Exception {Files.createDirectories(output);Files.writeString(output.resolve(name),new GsonBuilder().setPrettyPrinting().create().toJson(j));}
}
