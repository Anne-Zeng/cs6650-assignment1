package skitrak.consumer;

import com.rabbitmq.client.*;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import skitrak.common.Topology;

/** Used only by the owning resort lane; this channel already has publisher confirms enabled. */
final class ConfirmedDeadLetter {
  private ConfirmedDeadLetter() { }
  static void publish(Channel channel, Delivery delivery, int resort, String reason, long timeout) throws Exception {
    AtomicBoolean returned = new AtomicBoolean();
    ReturnListener listener = (code, text, exchange, key, props, body) -> returned.set(true);
    channel.addReturnListener(listener);
    try {
      AMQP.BasicProperties original = delivery.getProperties();
      Map<String,Object> headers = new HashMap<>();
      if (original != null && original.getHeaders() != null) headers.putAll(original.getHeaders());
      headers.put("quarantine-reason", reason == null ? "permanent message error" : reason.substring(0, Math.min(512, reason.length())));
      headers.put("quarantine-time", Instant.now().toString());
      headers.put("original-exchange", delivery.getEnvelope().getExchange());
      headers.put("original-routing-key", delivery.getEnvelope().getRoutingKey());
      AMQP.BasicProperties.Builder props = original == null ? new AMQP.BasicProperties.Builder() : original.builder();
      channel.basicPublish(Topology.DEAD_EXCHANGE, "resort." + resort, true,
          props.deliveryMode(2).headers(headers).build(), delivery.getBody());
      channel.waitForConfirmsOrDie(timeout);
      if (returned.get()) throw new IOException("No quarantine queue binding");
    } finally { channel.removeReturnListener(listener); }
  }
}
