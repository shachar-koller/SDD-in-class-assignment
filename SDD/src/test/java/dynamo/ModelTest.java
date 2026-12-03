package dynamo;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;import java.nio.file.Path;import java.util.*;import static org.junit.jupiter.api.Assertions.*;
class ModelTest {
 @TempDir Path dir;
 Version v(String value,String node,long counter){return new Version(value,new TreeMap<>(Map.of(node,counter)),UUID.randomUUID().toString());}
 @Test void clocks(){Version a=v("a","n1",1), b=v("b","n1",2), c=v("c","n2",1);assertTrue(b.dominates(a));assertFalse(b.dominates(c));assertEquals(Set.of(b,c),new HashSet<>(Version.merge(List.of(a,b,c,b))));}
 @Test void ring(){var ms=List.of(new Member("a","http://a"),new Member("b","http://b"),new Member("c","http://c"));var ring=new Ring(ms,128);assertEquals(384,ring.ring.size());assertEquals(3,new HashSet<>(ring.preference("key")).size());assertEquals(ring.preference("key"),new Ring(ms.reversed(),128).preference("key"));}
 @Test void persistence()throws Exception{Version a=v("a","n1",1);Write hint=new Write("k",a,"n2");try(Store s=new Store(dir)){s.write(new Write("k",a,null));s.write(hint);}try(Store s=new Store(dir)){assertEquals(List.of(a),s.read("k"));assertEquals(1,s.hints.size());s.removeHint(Store.hintId(hint));}try(Store s=new Store(dir)){assertTrue(s.hints.isEmpty());assertEquals(List.of(a),s.read("k"));}}
 @Test void truncatedTail()throws Exception{Version a=v("a","n1",1);try(Store s=new Store(dir)){s.write(new Write("k",a,null));}java.nio.file.Files.write(dir.resolve("wal.bin"),new byte[]{0,0},java.nio.file.StandardOpenOption.APPEND);try(Store s=new Store(dir)){assertEquals(List.of(a),s.read("k"));}}
}
