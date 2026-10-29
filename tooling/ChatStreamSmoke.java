package dev.pocket.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Standalone, paid-inference-free subprocess fixture for the production stream framer. */
public final class ChatStreamSmoke {
    private static void require(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static void rejects(byte[] bytes,int line,int turn,String description)throws Exception {
        try{
            ChatStream.read(new ByteArrayInputStream(bytes),value->{},line,turn);
            throw new AssertionError(description+" was accepted");
        }catch(IOException expected){}
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0&&args[0].equals("child")){
            byte[] first="{\"type\":\"text_delta\",\"text\":\"**Hello 🌍\"}\r\n".getBytes(StandardCharsets.UTF_8);
            // Deliberately split the four-byte character across actual pipe writes.
            for(byte value:first){System.out.write(value);System.out.flush();Thread.sleep(2);}
            Thread.sleep(700);
            System.out.print("{\"type\":\"text\",\"part\":{\"text\":\"**Hello 🌍**\"}}");
            System.out.flush();
            return;
        }
        String java=new java.io.File(System.getProperty("java.home"),"bin/java").getPath();
        Process child=new ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),ChatStreamSmoke.class.getName(),"child").start();
        List<String> events=new ArrayList<>();
        try{
            ChatStream.read(child.getInputStream(),line->{
                if(events.isEmpty())require(child.isAlive(),"First event arrived only after process exit");
                events.add(line);
            });
            require(child.waitFor()==0,"Fixture subprocess failed");
            require(events.size()==2,"Expected a live event and final non-newline event");
            require(events.get(0).equals("{\"type\":\"text_delta\",\"text\":\"**Hello 🌍\"}"),"Incremental Unicode/CRLF corruption");
            require(events.get(1).equals("{\"type\":\"text\",\"part\":{\"text\":\"**Hello 🌍**\"}}"),"EOF lost the partial final line");
        }finally{child.destroyForcibly();}
        rejects(new byte[]{(byte)0xf0,(byte)0x9f},100,100,"Incomplete UTF-8");
        rejects(new byte[]{(byte)0xc3,0x28},100,100,"Malformed UTF-8");
        rejects("12345\n".getBytes(StandardCharsets.UTF_8),4,100,"Oversized event");
        rejects("1\n2\n3\n".getBytes(StandardCharsets.UTF_8),10,5,"Oversized turn");
        try{
            ChatStream.read(new ByteArrayInputStream("event\n".getBytes(StandardCharsets.UTF_8)),line->{throw new IOException("consumer failure");});
            throw new AssertionError("Consumer failure was swallowed");
        }catch(IOException expected){require(expected.getMessage().equals("consumer failure"),"Wrong consumer failure");}
        System.out.println("PASS: live subprocess updates, split UTF-8, CRLF, final partial line, explicit framing limits and errors");
    }
    private ChatStreamSmoke(){}
}
