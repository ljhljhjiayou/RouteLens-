package io.routelens.task;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.*;
import static io.routelens.task.PlanPreview.*;

record Limits(int requests,long input,long output,long durationSeconds,int concurrency,Map<String,String> amounts) {
    static final long MAX_TOKENS=600_000_000_000L;
    static final long MAX_SECONDS=Long.MAX_VALUE/1_000_000_000;

    static Limits parse(JsonNode node,int slots) {
        fields(node,"budget","requests","input","output","durationSeconds","concurrency","amounts");
        var amounts=new TreeMap<String,String>();
        if (node.has("amounts")) {
            var entries=node.get("amounts");
            if (!entries.isObject() || entries.isEmpty()) throw new Invalid("budget.amounts");
            entries.fields().forEachRemaining(e -> {
                String value=e.getValue().textValue();
                try {
                    if (Currency.getInstance(e.getKey()).getDefaultFractionDigits()<0 ||
                            value==null || !value.matches("[0-9]{1,24}(\\.[0-9]{1,14})?")) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) { throw new Invalid("budget.amounts"); }
                amounts.put(e.getKey(),value);
            });
        }
        return new Limits((int)number(node,"requests",0,slots),number(node,"input",0,MAX_TOKENS),
                number(node,"output",0,MAX_TOKENS),number(node,"durationSeconds",1,MAX_SECONDS),
                (int)number(node,"concurrency",1,2),Collections.unmodifiableMap(amounts));
    }

    private static long number(JsonNode node,String key,long min,long max) {
        var v=node.path(key);
        if (!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<min || v.longValue()>max)
            throw new Invalid("budget."+key);
        return v.longValue();
    }

    Map<String,String> gaps(Summary total) {
        var result=new TreeMap<String,String>();
        result.put("requests",""+Math.max(0,total.requests()-requests));
        result.put("input",""+Math.max(0,total.input()-input));
        result.put("output",""+Math.max(0,total.output()-output));
        amounts.forEach((currency,limit)->result.put(currency,new BigDecimal(total.known().getOrDefault(currency,"0"))
                .subtract(new BigDecimal(limit)).max(BigDecimal.ZERO).stripTrailingZeros().toPlainString()));
        return result;
    }
}
