// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.IOException;
import java.util.*;

/** Bounded flat string-object format also supported by the report compatibility reader.
 * Retain original lexical string tokens to avoid transcoding values or promoting JSON to canonical text.
 */
final class LogRecordJson {
    static final class Field {
        final String key,value,keyToken,valueToken;
        Field(String key,String value,String keyToken,String valueToken){this.key=key;this.value=value;this.keyToken=keyToken;this.valueToken=valueToken;}
    }
    private final String text;private int pos;
    private LogRecordJson(String text){this.text=text;}
    static List<Field> parse(String text)throws IOException{
        if(text.length()>65536)throw new IOException("Unsupported JSON log record");
        return new LogRecordJson(text).parse();
    }
    private void ws(){while(pos<text.length()&&" \t\r\n".indexOf(text.charAt(pos))>=0)pos++;}
    private void take(char expected)throws IOException{ws();if(pos>=text.length()||text.charAt(pos++)!=expected)throw new IOException("Unsupported JSON log record");}
    private String[] string()throws IOException{
        ws();int start=pos;take('"');StringBuilder decoded=new StringBuilder();
        while(pos<text.length()){
            char c=text.charAt(pos++);
            if(c=='"')return new String[]{decoded.toString(),text.substring(start,pos)};
            if(c<32)throw new IOException("Unsupported JSON log record");
            if(c!='\\'){decoded.append(c);continue;}
            if(pos>=text.length())throw new IOException("Unsupported JSON log record");
            switch(c=text.charAt(pos++)){
                case '"':case '\\':case '/':decoded.append(c);break;
                case 'b':decoded.append('\b');break;case 'f':decoded.append('\f');break;case 'n':decoded.append('\n');break;case 'r':decoded.append('\r');break;case 't':decoded.append('\t');break;
                case 'u':
                    if(pos+4>text.length())throw new IOException("Unsupported JSON log record");
                    String hex=text.substring(pos,pos+4);if(!hex.matches("[0-9A-Fa-f]{4}"))throw new IOException("Unsupported JSON log record");
                    decoded.append((char)Integer.parseInt(hex,16));pos+=4;break;
                default:throw new IOException("Unsupported JSON log record");
            }
        }
        throw new IOException("Unsupported JSON log record");
    }
    private List<Field> parse()throws IOException{
        List<Field> fields=new ArrayList<>();take('{');ws();
        if(pos<text.length()&&text.charAt(pos)=='}')pos++;
        else while(true){
            if(fields.size()>=256)throw new IOException("JSON log field limit");
            String[] key=string();take(':');String[] value=string();fields.add(new Field(key[0],value[0],key[1],value[1]));
            ws();if(pos>=text.length())throw new IOException("Unsupported JSON log record");
            char c=text.charAt(pos++);if(c=='}')break;if(c!=',')throw new IOException("Unsupported JSON log record");
        }
        ws();if(pos!=text.length())throw new IOException("Unsupported JSON log record");return fields;
    }
    static String render(List<Field> fields,boolean conflict){
        StringJoiner join=new StringJoiner(",","{","}\n");
        for(Field f:fields)join.add(f.keyToken+":"+f.valueToken);
        if(conflict&&fields.stream().noneMatch(f->f.key.equalsIgnoreCase("SanitizationConflict")&&f.value.trim().equals("1")))join.add("\"SanitizationConflict\":\"1\"");
        return join.toString();
    }
}
