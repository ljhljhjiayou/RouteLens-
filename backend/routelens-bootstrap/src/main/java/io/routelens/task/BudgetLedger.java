package io.routelens.task;

import java.math.BigDecimal;
import java.util.*;
import static java.math.BigDecimal.*;

/** 只在预算行锁内修改。数据库 JSON 中金额及大整数均以十进制字符串表示。 */
record BudgetLedger(Limits limits,Map<String,BigDecimal> reserved,Map<String,BigDecimal> used,
                    Map<String,BigDecimal> frozen) {
    BudgetLedger(Limits limits) { this(limits,new TreeMap<>(),new TreeMap<>(),new TreeMap<>()); }

    record Cell(int group,String side,int count,io.routelens.chat.Protocol protocol,String digest,Long input,Long output,
                PlanPreview.Quote quote,List<String> missing) {
        Map<String,BigDecimal> cost(long in,long out) {
            var amounts=new TreeMap<String,BigDecimal>();
            amounts.put("requests",ONE);
            amounts.put("input",valueOf(in));
            amounts.put("output",valueOf(out));
            if (quote.amount()!=null) {
                BigDecimal price=quote.perCall()!=null ? new BigDecimal(quote.perCall())
                        : PlanPreview.usagePrice(quote.inputPrice(),quote.outputPrice(),in,out);
                amounts.put(quote.currency(),price);
            }
            return amounts;
        }
    }

    record Balance(BigDecimal available,BigDecimal excess) {}
    Map<String,Balance> balances() {
        var caps=new LinkedHashMap<String,BigDecimal>();
        caps.put("requests",valueOf(limits.requests()));
        caps.put("input",valueOf(limits.input()));
        caps.put("output",valueOf(limits.output()));
        limits.amounts().forEach((k,v)->caps.put(k,new BigDecimal(v)));
        var result=new LinkedHashMap<String,Balance>();
        caps.forEach((k,v)-> {
            var left=v.subtract(used.getOrDefault(k,ZERO)).subtract(reserved.getOrDefault(k,ZERO))
                    .subtract(frozen.getOrDefault(k,ZERO));
            result.put(k,new Balance(left.max(ZERO),left.negate().max(ZERO)));
        });
        return result;
    }

    String shortage(Map<String,BigDecimal> extra) {
        for (var e:balances().entrySet()) {
            var b=e.getValue();
            if (b.excess.signum()>0 || b.available.compareTo(extra.getOrDefault(e.getKey(),ZERO))<0)
                return e.getKey();
        }
        return null;
    }

    static void merge(Map<String,BigDecimal> target,Map<String,BigDecimal> delta) {
        delta.forEach((k,v)->target.merge(k,v,BigDecimal::add));
    }
    void release(Map<String,BigDecimal> delta) {
        delta.forEach((k,v)->reserved.put(k,reserved.get(k).subtract(v)));
    }
}
