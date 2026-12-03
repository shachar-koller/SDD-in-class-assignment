package dynamo;
import java.util.concurrent.*;import java.util.concurrent.atomic.*;import java.util.*;
final class Metrics {
 final ConcurrentHashMap<String,LongAdder> counts=new ConcurrentHashMap<>();
 final ConcurrentHashMap<String,DoubleAdder> sums=new ConcurrentHashMap<>();
 final double[] buckets={.001,.005,.01,.025,.05,.075,.1,.25,.5,1,2,5};
 void inc(String name){counts.computeIfAbsent(name,k->new LongAdder()).increment();}
 void observe(String op,long nanos){double sec=nanos/1e9;for(double b:buckets)if(sec<=b)inc("dynamo_request_duration_seconds_bucket{operation=\""+op+"\",le=\""+b+"\"}");inc("dynamo_request_duration_seconds_bucket{operation=\""+op+"\",le=\"+Inf\"}");inc("dynamo_request_duration_seconds_count{operation=\""+op+"\"}");sums.computeIfAbsent("dynamo_request_duration_seconds_sum{operation=\""+op+"\"}",k->new DoubleAdder()).add(sec);}
 String render(){StringBuilder b=new StringBuilder("# TYPE dynamo_request_duration_seconds histogram\n");new TreeMap<>(counts).forEach((k,v)->b.append(k).append(' ').append(v.sum()).append('\n'));new TreeMap<>(sums).forEach((k,v)->b.append(k).append(' ').append(v.sum()).append('\n'));return b.toString();}
}
