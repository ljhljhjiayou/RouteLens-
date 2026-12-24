package io.routelens.task;

import com.fasterxml.jackson.databind.JsonNode;
import io.routelens.chat.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static io.routelens.task.EvaluationEndpoint.*;

final class PlanPreview {
    static final int VERSION_ID = 1;
    static class Invalid extends IllegalArgumentException {
        final String field;
        final int status;
        Invalid(String field) { this(field,400); }
        Invalid(String field,int status) { this.field=field; this.status=status; }
    }

    static void fields(JsonNode obj,String path,String... allowed) {
        if (!obj.isObject()) throw new Invalid(path);
        var names=List.of(allowed);
        obj.fieldNames().forEachRemaining(k -> { if (!names.contains(k)) throw new Invalid(path); });
    }

    static ChatRequest.Scope target(JsonNode node,String path,String owner,String key) {
        Protocol p;
        try { p=Protocol.valueOf(node.path("protocol").textValue()); }
        catch (IllegalArgumentException | NullPointerException e) { throw new Invalid(path+".protocol"); }
        try { return PlanningInput.scope(owner,key,node.path("root").textValue(),p); }
        catch (IllegalArgumentException e) { throw new Invalid(path+".root"); }
    }

    record Quote(String mode,String currency,String perCall,String inputPrice,String outputPrice,
                 String amount,List<String> missing) {}
    record Item(int group,String side,Protocol protocol,String model,int requests,Integer outputLimit,
                Long input,Long output,boolean inheritedInput,boolean inheritedOutput,Quote quote,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Range range) {
        @Override public String toString() { return "Item[private]"; }
    }
    record Summary(int requests,long input,long output,int missingInput,int missingOutput,
                   Map<String,String> known,int unknown) {}
    record Group(int group,List<Item> items,boolean duplicate,boolean sameTarget,Summary summary) {}
    record Result(int planVersion,int promptVersion,String prompt,String mode,Instant estimatedAt,
                  List<Group> groups,Map<String,Summary> sides,Summary total,
                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Check check) {
        @Override public String toString() { return "Preview[private]"; }
    }

    static Result preview(JsonNode body,Instant now) {
        return preview(body,now,30);
    }

    static Result preview(JsonNode body,Instant now,long minimumSeconds) {
        boolean deep=body.path("planVersion").isInt() && body.path("planVersion").intValue()==2;
        if (deep) fields(body,"plan","planVersion","promptVersion","mode","a","b","defaults","rows","depth","budget");
        else {
            version(body,"planVersion",VERSION_ID);
            fields(body,"plan","planVersion","promptVersion","mode","a","b","defaults","rows");
        }
        int n=deep ? depth(body.path("depth")) : 1;
        version(body,"promptVersion",VERSION);
        String mode=body.path("mode").asText();
        var sides=switch(mode) {
            case "SINGLE" -> List.of("a");
            case "PAIRED" -> List.of("a","b");
            default -> throw new Invalid("mode");
        };
        if (sides.size()==1 && body.has("b")) throw new Invalid("b");
        var targets=new LinkedHashMap<String,ChatRequest.Scope>();
        for (String side:sides) {
            var end=body.path(side);
            fields(end,side,"root","protocol");
            targets.put(side,target(end,side,"preview","plan"));
        }
        boolean same=targets.get("a").equals(targets.get("b"));
        var defaults=body.path("defaults");
        if (body.has("defaults")) fields(defaults,"defaults","input","output");
        Long in=count(defaults,"defaults","input",null),out=count(defaults,"defaults","output",null);
        var rows=body.path("rows");
        if (!rows.isArray() || rows.isEmpty() || rows.size()>5) throw new Invalid("rows");
        Limits limits=deep ? Limits.parse(body.path("budget"),rows.size()*sides.size()*n) : null;
        var groups=new ArrayList<Group>();
        var seen=new HashSet<List<String>>();
        var all=new ArrayList<Item>();
        for (int i=0;i<rows.size();i++) {
            String path="rows."+i;
            var row=rows.get(i);
            fields(row,path,sides.toArray(String[]::new));
            var items=new ArrayList<Item>();
            for (String side:sides) {
                var cell=row.path(side);
                String at=path+"."+side;
                fields(cell,at,"model","input","output","quote");
                String id=cell.path("model").textValue();
                if (!PlanningInput.model(id)) throw new Invalid(at+".model");
                var scope=targets.get(side);
                try { new ChatRequest(scope,id,PROMPT,true).validateSize(); }
                catch (IllegalArgumentException e) { throw new Invalid(at+".model"); }
                Long x=count(cell,at,"input",in),y=count(cell,at,"output",out);
                Integer max=scope.protocol()==Protocol.CHAT ? null : 256;
                if (max!=null && y!=null && y>max) throw new Invalid(at+".output");
                Quote rate=quote(cell.path("quote"),at+".quote",x,y);
                items.add(new Item(i+1,side,scope.protocol(),id,n,max,x,y,!cell.has("input") && x!=null,
                        !cell.has("output") && y!=null,rate,
                        deep ? range(n,x,y,rate,limits) : null));
            }
            boolean duplicate=!seen.add(items.stream().map(Item::model).toList());
            groups.add(new Group(i+1,List.copyOf(items),duplicate,same,sum(items)));
            all.addAll(items);
        }
        var sums=new LinkedHashMap<String,Summary>();
        for (String side:sides) sums.put(side,sum(all.stream().filter(it -> side.equals(it.side)).toList()));
        var total=sum(all);
        return new Result(deep?2:VERSION_ID,VERSION,PROMPT,mode,now,List.copyOf(groups),Collections.unmodifiableMap(sums),total,
                deep ? new Check(limits,minimumSeconds,limits.gaps(total)) : null);
    }

    record Range(int first,int last,String subtotal,List<String> missing) {}
    record Check(Limits limits,long minimumSeconds,Map<String,String> gaps) {}

    private static Range range(int n,Long x,Long y,Quote q,Limits limits) {
        var missing=new ArrayList<String>();
        if (x==null) missing.add("input");
        if (y==null) missing.add("output");
        if (!limits.amounts().isEmpty()) {
            if (q.amount==null) missing.add("quote");
            if (q.currency!=null && !limits.amounts().containsKey(q.currency)) missing.add("amounts");
        }
        return new Range(1,n,q.amount==null ? null : new BigDecimal(q.amount).multiply(BigDecimal.valueOf(n)).toPlainString(),
                List.copyOf(missing));
    }

    private static int depth(JsonNode node) {
        fields(node,"depth","mode","count");
        if ("CUSTOM".equals(node.path("mode").asText())) {
            var count=node.path("count");
            if (!count.isInt() || count.intValue()<1 || count.intValue()>60) throw new Invalid("depth.count");
            return count.intValue();
        }
        if (node.has("count")) throw new Invalid("depth.count");
        return switch(node.path("mode").asText()) {
            case "QUICK" -> 5;
            case "STANDARD" -> 20;
            case "DEEP" -> 60;
            default -> throw new Invalid("depth.mode");
        };
    }

    private static void version(JsonNode body,String key,int expected) {
        if (!body.path(key).isInt()) throw new Invalid(key);
        if (body.get(key).intValue()!=expected) throw new Invalid(key,409);
    }

    private static Long count(JsonNode node,String path,String name,Long fallback) {
        if (!node.has(name)) return fallback;
        var v=node.get(name);
        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.longValue()<0 || v.longValue()>1_000_000_000)
            throw new Invalid(path+"."+name);
        return v.longValue();
    }

    private static String price(JsonNode q,String path,String key) {
        if (!q.has(key)) return null;
        String value=q.path(key).textValue();
        if (value==null || !value.matches("[0-9]{1,12}(\\.[0-9]{1,8})?")) throw new Invalid(path+"."+key);
        return value;
    }

    static BigDecimal usagePrice(String inputPrice,String outputPrice,long input,long output) {
        return new BigDecimal(inputPrice).multiply(BigDecimal.valueOf(input))
                .add(new BigDecimal(outputPrice).multiply(BigDecimal.valueOf(output))).movePointLeft(6);
    }

    private static Quote quote(JsonNode q,String path,Long input,Long output) {
        if (!q.isMissingNode()) fields(q,path,"mode","currency","perCall","inputPrice","outputPrice");
        String mode=q.path("mode").textValue(),currency=q.path("currency").textValue();
        if (q.has("mode") && !"PER_CALL".equals(mode) && !"PER_MILLION".equals(mode)) throw new Invalid(path+".mode");
        if (q.has("currency")) {
            try {
                if (currency==null || Currency.getInstance(currency).getDefaultFractionDigits()<0)
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException invalid) { throw new Invalid(path+".currency"); }
        }
        String call=price(q,path,"perCall"),x=price(q,path,"inputPrice"),y=price(q,path,"outputPrice");
        if ((call!=null && (x!=null || y!=null || "PER_MILLION".equals(mode)))
                || ("PER_CALL".equals(mode) && (x!=null || y!=null))) throw new Invalid(path);
        var missing=new ArrayList<String>();
        if (currency==null) missing.add("currency");
        if (mode==null) missing.add("mode");
        else if (mode.equals("PER_CALL")) {
            if (call==null) missing.add("perCall");
        } else {
            if (x==null) missing.add("inputPrice");
            if (y==null) missing.add("outputPrice");
            if (input==null) missing.add("input");
            if (output==null) missing.add("output");
        }
        // 缺一项就不合计半笔费用。按百万折算只移动小数点，不提前舍入。
        String amount=null;
        if (missing.isEmpty()) amount=call!=null ? call : usagePrice(x,y,input,output).stripTrailingZeros().toPlainString();
        return new Quote(mode,currency,call,x,y,amount,List.copyOf(missing));
    }

    private static Summary sum(List<Item> items) {
        long input=0,output=0;
        int requests=0,mi=0,mo=0,unknown=0;
        var amounts=new TreeMap<String,BigDecimal>();
        for (var i:items) {
            requests+=i.requests;
            if (i.input==null) mi+=i.requests; else input+=i.input*i.requests;
            if (i.output==null) mo+=i.requests; else output+=i.output*i.requests;
            if (i.quote.amount==null) unknown+=i.requests;
            else amounts.merge(i.quote.currency,new BigDecimal(i.quote.amount).multiply(BigDecimal.valueOf(i.requests)),BigDecimal::add);
        }
        var known=new TreeMap<String,String>();
        amounts.forEach((currency,value) -> known.put(currency,value.toPlainString()));
        return new Summary(requests,input,output,mi,mo,Collections.unmodifiableMap(known),unknown);
    }
}
