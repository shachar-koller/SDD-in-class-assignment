package dynamo;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

record Member(String id, String url) implements Serializable {}
record Version(String value, TreeMap<String,Long> clock, String requestId) implements Serializable {
    boolean dominates(Version other) {
        boolean greater=false;
        Set<String> keys=new HashSet<>(clock.keySet()); keys.addAll(other.clock.keySet());
        for(String k:keys){long a=clock.getOrDefault(k,0L), b=other.clock.getOrDefault(k,0L); if(a<b)return false; if(a>b)greater=true;}
        return greater;
    }
    static List<Version> merge(Collection<Version> input){
        List<Version> unique=new ArrayList<>(new LinkedHashSet<>(input));
        return unique.stream().filter(v->unique.stream().noneMatch(w->w.dominates(v))).sorted(Comparator.comparing(Version::requestId).thenComparing(Version::value).thenComparing(v->v.clock().toString())).toList();
    }
}
record Write(String key, Version version, String hint) implements Serializable {}
record Entry(String key, List<Version> versions) implements Serializable {}
record Membership(long epoch, String author, TreeMap<String,Member> members) implements Serializable {
    boolean newer(Membership o){return epoch>o.epoch || (epoch==o.epoch && author.compareTo(o.author)>0);}
}
final class Ring {
    final NavigableMap<String,Member> ring=new TreeMap<>();
    Ring(Collection<Member> members,int virtual){for(Member m:members)for(int i=0;i<virtual;i++)ring.put(hash(m.id()+":"+i),m);}
    List<Member> preference(String key){String h=hash(key); LinkedHashSet<Member> result=new LinkedHashSet<>(ring.tailMap(h,true).values());result.addAll(ring.headMap(h,false).values());return List.copyOf(result);}
    static String hash(String s){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
final class Wire {
    static byte[] encode(Object o)throws IOException{var b=new ByteArrayOutputStream();try(var out=new ObjectOutputStream(b)){out.writeObject(o);}return b.toByteArray();}
    static Object decode(byte[] b)throws IOException,ClassNotFoundException{try(var in=new ObjectInputStream(new ByteArrayInputStream(b))){in.setObjectInputFilter(info->{if(info.depth()>30||info.references()>200000||info.streamBytes()>16000000)return ObjectInputFilter.Status.REJECTED;Class<?> c=info.serialClass();if(c==null)return ObjectInputFilter.Status.UNDECIDED;while(c.isArray())c=c.getComponentType();String n=c.getName();return c.isPrimitive()||n.startsWith("java.lang.")||n.startsWith("java.util.")||n.startsWith("dynamo.")?ObjectInputFilter.Status.ALLOWED:ObjectInputFilter.Status.REJECTED;});return in.readObject();}}
}
