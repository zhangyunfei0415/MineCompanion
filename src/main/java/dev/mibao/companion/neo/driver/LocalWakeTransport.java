// Kept in the driver-owned source directory; LocalWake has package visibility.
package dev.mibao.companion.neo.harness;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.driver.WakeQueue;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Adapts the existing instance-local wake transport to the coordinator's owner-thread queue. */
public final class LocalWakeTransport implements WakeQueue.Transport {
  private final LocalWake wake = new LocalWake();
  private final Path configFile;
  private final Executor owner;
  private CompletableFuture<Integer> response;

  public LocalWakeTransport(Path configFile, Executor owner) {
    this.configFile = Objects.requireNonNull(configFile);
    this.owner = Objects.requireNonNull(owner);
  }

  @Override
  public CompletableFuture<Integer> send(String url, JsonObject payload, BooleanSupplier authorized) {
    if (response != null) throw new IllegalStateException("Wake delivery already in flight");
    wake.reset();
    try {
      var config = HarnessConfig.read(configFile);
      if (!url.equals(config.wakeUrl()) || url.isBlank() || !authorized.getAsBoolean()) {
        return CompletableFuture.completedFuture(0);
      }
      response = new CompletableFuture<>();
      wake.send(config.wakeUrl(), config.wakeToken(), payload, authorized, owner);
      return response;
    } catch (IOException invalidConfig) {
      return CompletableFuture.completedFuture(0);
    }
  }

  @Override
  public void tick() {
    if (response == null) return;
    var status = wake.statusJson();
    if ("SENDING".equals(status.get("last_stage").getAsString())) return;
    var finished = response;
    response = null;
    int http = status.get("last_http_status").getAsInt();
    finished.complete(http == 200 && !"DELIVERED".equals(status.get("last_stage").getAsString()) ? 0 : http);
  }

  @Override
  public void reset() {
    wake.reset();
    var previous = response;
    response = null;
    if (previous != null) previous.cancel(false);
  }
}
