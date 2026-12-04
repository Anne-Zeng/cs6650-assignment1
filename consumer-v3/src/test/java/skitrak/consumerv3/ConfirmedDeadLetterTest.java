package skitrak.consumerv3;

import com.rabbitmq.client.*;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import static org.junit.Assert.*;
import skitrak.common.Topology;

public class ConfirmedDeadLetterTest {
  private Channel channel(boolean route, boolean confirm, AtomicBoolean confirmed) {
    final ReturnListener[] listener = new ReturnListener[1];
    return (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class}, (p,m,a)-> {
      switch(m.getName()) {
        case "addReturnListener": listener[0]=(ReturnListener)a[0]; return null;
        case "removeReturnListener": return true;
        case "basicPublish":
          assertEquals(Topology.DEAD_EXCHANGE,a[0]); assertEquals("resort.3",a[1]); assertTrue((Boolean)a[2]);
          assertEquals(Integer.valueOf(2),((AMQP.BasicProperties)a[3]).getDeliveryMode());
          if(!route) listener[0].handleReturn(312,"NO_ROUTE",(String)a[0],(String)a[1],(AMQP.BasicProperties)a[3],(byte[])a[4]);
          return null;
        case "waitForConfirmsOrDie":
          if(!confirm) throw new IOException("no confirm"); confirmed.set(true); return null;
        default: return null;
      }
    });
  }
  private Delivery message() { return new Delivery(new Envelope(7,false,"skitrak.exchange","resort.3"),
      new AMQP.BasicProperties.Builder().messageId("bad-7").build(),"bad json".getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
  @Test public void quarantineIsPersistentMandatoryAndConfirmed() throws Exception {
    AtomicBoolean confirmed=new AtomicBoolean();
    ConfirmedDeadLetter.publish(channel(true,true,confirmed),message(),3,"invalid JSON",1000);
    assertTrue(confirmed.get());
  }
  @Test public void returnedMessageIsNotConsideredParked() {
    assertThrows(IOException.class,()->ConfirmedDeadLetter.publish(channel(false,true,new AtomicBoolean()),message(),3,"invalid",1000));
  }
  @Test public void missingConfirmIsNotConsideredParked() {
    assertThrows(IOException.class,()->ConfirmedDeadLetter.publish(channel(true,false,new AtomicBoolean()),message(),3,"invalid",1000));
  }
}
