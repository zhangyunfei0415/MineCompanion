package dev.mibao.companion.neo.harness;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** One in-flight notification, authenticated by the instance-local receiver. */
final class LocalWake {
  private final HttpClient client = HttpClient.newBuilder()
      .proxy(ProxySelector.of(null))
      .connectTimeout(Duration.ofSeconds(2))
      .followRedirects(HttpClient.Redirect.NEVER)
      .version(HttpClient.Version.HTTP_1_1)
      .build();
  private CompletableFuture<HttpResponse<String>> pending;
  private String stage = "IDLE";
  private String mentionId = "";
  private int httpStatus;

  void send(String url, String token, JsonObject payload, BooleanSupplier stillAuthorized,
      Executor owner) {
    if (pending != null || !stillAuthorized.getAsBoolean()) return;
    mentionId = payload.get("mention_id").getAsString();
    stage = "SENDING";
    httpStatus = 0;
    try {
      var request = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(4))
          .header("Content-Type", "application/json")
          .header("Authorization", "Bearer " + token)
          .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
          .build();
      var delivery = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
      pending = delivery;
      delivery.whenCompleteAsync((response, error) -> {
        if (pending != delivery) return;
        pending = null;
        if (!stillAuthorized.getAsBoolean()) {
          stage = "REVOKED";
          mentionId = "";
          return;
        }
        httpStatus = response == null ? 0 : response.statusCode();
        stage = error == null && accepted(response, mentionId) ? "DELIVERED" : "FAILED";
      }, owner);
    } catch (IllegalArgumentException invalid) {
      stage = "FAILED";
    }
  }

  private static boolean accepted(HttpResponse<String> response, String expectedMention) {
    if (response.statusCode() != 200 || response.body().length() > 4096) return false;
    try {
      JsonObject data = JsonParser.parseString(response.body()).getAsJsonObject();
      return "DELIVERED".equals(NeoHarness.string(data, "stage", ""))
          && expectedMention.equals(NeoHarness.string(data, "mention_id", ""))
          && data.get("accepted").getAsBoolean();
    } catch (RuntimeException invalid) {
      return false;
    }
  }

  void reset() {
    var delivery = pending;
    pending = null;
    if (delivery != null) delivery.cancel(true);
    mentionId = "";
    stage = "IDLE";
    httpStatus = 0;
  }

  JsonObject statusJson() {
    var result = new JsonObject();
    result.addProperty("last_stage", stage);
    result.addProperty("last_mention_id", mentionId);
    result.addProperty("last_http_status", httpStatus);
    return result;
  }
}
