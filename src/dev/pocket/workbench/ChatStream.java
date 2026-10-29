package dev.pocket.workbench;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Strict incremental UTF-8 JSONL framing; never buffers an unbounded line or turn. */
final class ChatStream {
    static final int MAX_LINE_CHARS=1024*1024;
    static final int MAX_TURN_CHARS=8*1024*1024;
    interface Lines { void accept(String line)throws IOException; }

    static void read(InputStream input,Lines lines)throws IOException {
        read(input,lines,MAX_LINE_CHARS,MAX_TURN_CHARS);
    }
    static void read(InputStream input,Lines lines,int maxLine,int maxTurn)throws IOException {
        java.nio.charset.CharsetDecoder decoder=StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try(Reader reader=new InputStreamReader(input,decoder)){
            char[] buffer=new char[4096];
            StringBuilder line=new StringBuilder();
            int count,total=0;
            while((count=reader.read(buffer))!=-1){
                if(count>maxTurn-total)throw new IOException("Chat stream exceeded the turn limit.");
                total+=count;
                for(int n=0;n<count;n++){
                    char c=buffer[n];
                    if(c=='\n'){
                        emit(line,lines);
                        line.setLength(0);
                    }else{
                        if(line.length()>=maxLine)throw new IOException("Chat event exceeded the line limit.");
                        line.append(c);
                    }
                }
            }
            if(line.length()>0)emit(line,lines);
        }catch(java.nio.charset.CharacterCodingException invalid){
            throw new IOException("Chat stream contained malformed or incomplete UTF-8.",invalid);
        }
    }
    private static void emit(StringBuilder line,Lines lines)throws IOException {
        int length=line.length();
        if(length>0&&line.charAt(length-1)=='\r')length--;
        if(length>0)lines.accept(line.substring(0,length));
    }
    private ChatStream(){}
}
