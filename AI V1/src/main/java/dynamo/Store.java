package dynamo;
import java.io.*;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

final class Store implements AutoCloseable {
    final ConcurrentHashMap<String,List<Version>> data=new ConcurrentHashMap<>();
    final ConcurrentHashMap<String,Write> hints=new ConcurrentHashMap<>();
    FileChannel log; final Path path;
    record Event(String type,Write write,String id) implements Serializable {}
    Store(Path dir)throws Exception{Files.createDirectories(dir);path=dir.resolve("wal.bin");log=FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.READ,StandardOpenOption.WRITE);long good=0;while(good<log.size()){log.position(good);ByteBuffer n=ByteBuffer.allocate(4);if(!read(n))break;n.flip();int len=n.getInt();if(len<=0||len>16000000)throw new IOException("Corrupt WAL length at "+good);ByteBuffer b=ByteBuffer.allocate(len);if(!read(b))break;apply((Event)Wire.decode(b.array()));good=log.position();}log.truncate(good);log.position(good);}
    private boolean read(ByteBuffer b)throws IOException{while(b.hasRemaining()){if(log.read(b)<0)return false;}return true;}
    static String hintId(Write w){return Ring.hash(w.key()+"\0"+w.hint()+"\0"+w.version().requestId()+"\0"+w.version().clock());}
    private void apply(Event e){switch(e.type()){case "write"->data.compute(e.write().key(),(k,old)->{List<Version> all=new ArrayList<>(old==null?List.of():old);all.add(e.write().version());return Version.merge(all);});case "hint"->hints.put(e.id(),e.write());case "remove"->hints.remove(e.id());}}
    private synchronized void append(Event e)throws IOException{byte[] b=Wire.encode(e);ByteBuffer buf=ByteBuffer.allocate(4+b.length).putInt(b.length).put(b);buf.flip();long start=log.position();try{while(buf.hasRemaining())log.write(buf);log.force(true);}catch(IOException x){log.truncate(start);log.position(start);throw x;}apply(e);}
    synchronized void write(Write w)throws IOException{if(w.hint()!=null&&hints.containsKey(hintId(w)))return;if(w.hint()==null&&data.getOrDefault(w.key(),List.of()).stream().anyMatch(v->v.equals(w.version())||v.dominates(w.version())))return;append(new Event(w.hint()==null?"write":"hint",w,w.hint()==null?null:hintId(w)));}
    void removeHint(String id)throws IOException{append(new Event("remove",null,id));}
    List<Version> read(String key){List<Version> all=new ArrayList<>(data.getOrDefault(key,List.of()));for(Write h:hints.values())if(h.key().equals(key))all.add(h.version());return Version.merge(all);}
    synchronized void compact()throws IOException{
        Path tmp=path.resolveSibling("wal.compact.tmp");
        try(FileChannel target=FileChannel.open(tmp,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE)){
            for(var entry:data.entrySet())for(Version v:entry.getValue())writeFrame(target,new Event("write",new Write(entry.getKey(),v,null),null));
            for(var entry:hints.entrySet())writeFrame(target,new Event("hint",entry.getValue(),entry.getKey()));
            target.force(true);
        }
        log.close();try{Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{log=FileChannel.open(path,StandardOpenOption.READ,StandardOpenOption.WRITE);log.position(log.size());}
    }
    private static void writeFrame(FileChannel channel,Event e)throws IOException{byte[] b=Wire.encode(e);ByteBuffer frame=ByteBuffer.allocate(4+b.length).putInt(b.length).put(b);frame.flip();while(frame.hasRemaining())channel.write(frame);}
    public synchronized void close()throws IOException{log.close();}
}
