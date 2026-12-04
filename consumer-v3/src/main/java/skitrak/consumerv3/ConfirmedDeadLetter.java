package skitrak.consumerv3;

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
    //16–18 行安装退回监听器。如果交换机无法把消息路由到队列，就记下 returned=true
    AtomicBoolean returned = new AtomicBoolean();
    ReturnListener listener = (code, text, exchange, key, props, body) -> returned.set(true);
    channel.addReturnListener(listener);
    try {
      //21–28 行准备消息头，包括失败原因、隔离时间、原交换机和原路由键，便于以后追查是哪次刷卡失败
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
      //waitForConfirmsOrDie(timeout) 等待 broker 的发布确认，再检查消息有没有因无法路由而退回。
      // 失败就抛异常，ConsumerRuntime外层第 445 行不会执行，记录保持 published=0，可供重试
      channel.waitForConfirmsOrDie(timeout);
      if (returned.get()) throw new IOException("No quarantine queue binding");
    } finally { channel.removeReturnListener(listener); }
  }
}
