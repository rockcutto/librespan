package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Real Android Keystore and journal -> manager callback; no manager subclass or mock callback. */
@RunWith(AndroidJUnit4.class)
public class FossPushJournalLockOrderTest {
    static class Service extends XmppConnectionService {Service(Context c){attachBaseContext(c);}}
    @Test public void journalNeverHoldsQueueLockWhileCallingPushManager()throws Exception{
        final String namespace="journal-order-"+UUID.randomUUID();Context base=ApplicationProvider.getApplicationContext();Context c=new ContextWrapper(base){
            @Override public Context getApplicationContext(){return this;}
            @Override public SharedPreferences getSharedPreferences(String name,int mode){return super.getSharedPreferences(namespace+name,mode);}
        };
        FossPushEventJournal journal=new FossPushEventJournal(c);Field field=FossPushEventJournal.class.getDeclaredField("LOCK");field.setAccessible(true);Object lock=field.get(null);AtomicInteger reads=new AtomicInteger();
        FossPushStore store=new FossPushStore(c.getSharedPreferences(FossPushStore.FILE,0),create->{assertFalse(Thread.holdsLock(lock));reads.incrementAndGet();return FossPushStore.key(create);});
        FossPushStore.Record r=new FossPushStore.Record();r.accountUuid="fixture";r.generation="g";r.enabled=true;r.token="fixture-token-longer-than-twenty-characters";r.endpoint="https://push.example.test/e";store.write(r);int before=reads.get();
        Method write=FossPushEventJournal.class.getDeclaredMethod("write",JSONArray.class);write.setAccessible(true);synchronized(lock){write.invoke(journal,new JSONArray().put(new JSONObject().put("action","failed").put("token",r.token).put("value","NETWORK")));}
        journal.drain(new PushManagementService(new Service(c),store));assertTrue(reads.get()>before);assertFalse(journal.hasPending());
    }
}
