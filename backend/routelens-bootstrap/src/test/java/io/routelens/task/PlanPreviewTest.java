package io.routelens.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlanPreviewTest {
    final ObjectMapper json=new ObjectMapper();
    ObjectNode plan(int count,boolean pair) {
        var p=json.createObjectNode().put("mode",pair?"PAIRED":"SINGLE").put("planVersion",1).put("promptVersion",1);
        p.putObject("a").put("root","https://relay.example/v1").put("protocol","CHAT");
        if (pair) p.putObject("b").put("root","https://other.example/v1").put("protocol","MESSAGES");
        var rows=p.putArray("rows");
        for (int i=0;i<count;i++) {
            var row=rows.addObject();
            row.putObject("a").put("model",i==0?"Vendor/Foo-v2:Group":"vendor/Foo-v2:Group");
            if (pair) row.putObject("b").put("model","[VIP] ref");
        }
        return p;
    }
    PlanPreview.Result preview(ObjectNode p) { return PlanPreview.preview(p,Instant.EPOCH); }
    void bad(ObjectNode p) { assertThrows(PlanPreview.Invalid.class,()->preview(p)); }
    ObjectNode at(ObjectNode p,String path) { return (ObjectNode)p.at(path); }

    @Test void ordered() {
        assertEquals(1,preview(plan(1,false)).total().requests());
        assertEquals(5,preview(plan(5,false)).total().requests());
        var p=plan(5,true);
        var result=preview(p);
        assertEquals(result,preview(p));
        assertEquals(10,result.total().requests());
        assertEquals(10,result.total().unknown());
        assertTrue(result.total().known().isEmpty());
        var items=result.groups().getFirst().items();
        assertEquals("Vendor/Foo-v2:Group",items.getFirst().model());
        assertNull(items.getFirst().outputLimit());
        assertEquals("[VIP] ref",items.getLast().model());
        assertEquals(256,items.getLast().outputLimit());
        assertFalse(result.groups().get(1).duplicate());
        assertTrue(result.groups().get(2).duplicate());
    }

    @Test void invalid() {
        bad(plan(0,false)); bad(plan(6,true)); bad(plan(1,true).put("mode","SINGLE"));
        bad(plan(1,false).put("mode","PAIRED"));
        for (String key:new String[]{"planVersion","promptVersion"})
            assertEquals(409,assertThrows(PlanPreview.Invalid.class,()->preview(plan(1,false).put(key,3))).status);
        var p=plan(1,true);
        var a=at(p,"/rows/0/a");
        a.put("model","😀".repeat(512)); preview(p);
        for (String id:new String[]{"😀".repeat(513),"x\ny",""," x","x ","\ud800","x".repeat(65537)}) {
            a.put("model",id); bad(p);
        }
        a.put("model","a b");
        at(p,"/a").put("protocol","BAD"); bad(p);
        at(p,"/a").put("protocol","CHAT").put("root","https://relay.example/models"); bad(p);
        at(p,"/a").put("root","https://relay.example");
        at(p,"/rows/0").remove("b"); bad(p);
        bad(plan(1,false).put("secret","marker"));
    }

    @Test void estimates() {
        var p=plan(2,true);
        p.putObject("defaults").put("input",1000).put("output",200);
        at(p,"/rows/0/a").putObject("quote").put("mode","PER_CALL").put("perCall","0.02").put("currency","USD");
        at(p,"/rows/1/a").putObject("quote").put("mode","PER_CALL").put("perCall","0.10").put("currency","CNY");
        var q=at(p,"/rows/0/b").putObject("quote").put("mode","PER_MILLION").put("currency","USD")
                .put("inputPrice","2").put("outputPrice","8");
        at(p,"/rows/1/b").put("output",0).putObject("quote").put("currency","USD")
                .put("mode","PER_MILLION").put("inputPrice","2");
        var r=preview(p);
        assertEquals("0.0236",r.groups().getFirst().summary().known().get("USD"));
        assertEquals("0.0036",r.sides().get("b").known().get("USD"));
        assertEquals("0.10",r.total().known().get("CNY"));
        assertEquals(600,r.total().output());
        assertEquals(1,r.total().unknown());
        for (String bad:new String[]{"-1","1e5","0.000000001","1234567890123",""}) {
            q.put("inputPrice",bad); bad(p);
        }
        q.put("inputPrice","1").put("perCall","0"); bad(p);
        q.remove("perCall"); q.put("currency","bad"); bad(p);
    }

    @Test void limits() {
        var p=plan(5,true);
        at(p,"/b").put("protocol","CHAT");
        p.putObject("defaults").put("input",1_000_000_000);
        assertEquals(10_000_000_000L,preview(p).total().input());
        assertEquals(10,preview(p).total().missingOutput());
        at(p,"/a").put("protocol","RESPONSES");
        at(p,"/defaults").put("output",256); preview(p);
        at(p,"/defaults").put("output",257); bad(p);
        at(p,"/defaults").put("output",0.5); bad(p);
        var tiny=plan(3,false);
        tiny.putObject("defaults").put("input",1).put("output",0);
        for (int i=0;i<2;i++) at(tiny,"/rows/"+i+"/a").putObject("quote").put("currency","USD")
                .put("mode","PER_MILLION").put("inputPrice","0.01").put("outputPrice","0");
        at(tiny,"/rows/2/a").putObject("quote").put("currency","USD").put("mode","PER_CALL").put("perCall","0");
        assertEquals("0.00000002",preview(tiny).total().known().get("USD"));
        at(tiny,"/defaults").remove("output");
        assertEquals(2,preview(tiny).total().unknown());
        assertEquals("0",preview(tiny).total().known().get("USD"));
    }

    @Test void depths() {
        var p=plan(5,true).put("planVersion",2);
        var d=p.putObject("depth");
        var b=p.putObject("budget").put("input",0).put("output",0).put("requests",0).put("durationSeconds",30).put("concurrency",1);
        assertEquals(600,preview(p.put("planVersion",2).set("depth",d.put("mode","DEEP"))).total().missingInput());
        assertEquals(600,preview(p).total().unknown());
        d.put("mode","STANDARD"); assertEquals(200,preview(p).total().requests());
        d.put("mode","QUICK"); assertEquals(50,preview(p).total().requests());
        d.put("count",1); bad(p);
        d.put("mode","CUSTOM");
        for (int n:new int[]{1,60}) { d.put("count",n); assertEquals(n*10,preview(p).total().requests()); }
        for (int n:new int[]{0,61}) { d.put("count",n); bad(p); }
        d.put("count",1.1); bad(p); d.put("count",1);
        bad(p.deepCopy().put("planVersion",1)); bad(p.deepCopy().put("execute",true));
        b.put("requests",11); bad(p); b.put("requests",0).put("concurrency",3); bad(p);
        b.put("concurrency",2).putObject("amounts").put("USD","0.000000000000001"); bad(p);
    }

    @Test void pairedBudget() {
        var p=plan(1,true).put("planVersion",2);
        p.putObject("depth").put("mode","QUICK");
        p.putObject("defaults").put("input",1000).put("output",200);
        p.putObject("budget").put("input",10000).put("output",2000).put("requests",10)
                .put("durationSeconds",30).put("concurrency",2).putObject("amounts").put("USD","0.10");
        at(p,"/rows/0/a").putObject("quote").put("mode","PER_CALL").put("perCall","0.02").put("currency","USD");
        assertEquals(5,preview(p).total().unknown());
        assertEquals(java.util.List.of("quote"),preview(p).groups().getFirst().items().getLast().range().missing());
        at(p,"/rows/0/b").putObject("quote").put("mode","PER_MILLION").put("currency","USD")
                .put("inputPrice","2").put("outputPrice","8");
        var r=preview(p);
        assertEquals("0.1180",r.total().known().get("USD"));
        assertEquals("0.018",r.check().gaps().get("USD"));
        assertEquals(10000,r.total().input());
        assertEquals(2000,r.total().output());
    }
}
