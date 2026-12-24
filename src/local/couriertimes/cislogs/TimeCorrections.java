// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.util.Arrays;

final class TimeCorrections {
    static final String[] LABELS={"Login","First Arrival","Last Delivery","Logoff"};
    private static final String TIME="(?:[01][0-9]|2[0-3]):?[0-5][0-9]";
    static String normalize(int i,String value) {
        String s=value.trim();
        if(s.length()>256 || s.codePoints().anyMatch(c->Character.isISOControl(c)
            || Character.getType(c)==Character.LINE_SEPARATOR || Character.getType(c)==Character.PARAGRAPH_SEPARATOR))
            throw new IllegalArgumentException("Enter a single line (up to 256 characters)");
        if(s.isEmpty() || s.equalsIgnoreCase("UNKNOWN"))return "UNKNOWN";
        int split=s.indexOf(' ');
        String time=split<0?s:s.substring(0,split);
        if(time.equalsIgnoreCase("UNKNOWN") && (i==1 || i==2) && split>=0)
            return "UNKNOWN "+s.substring(split+1).trim();
        if(!time.matches(TIME) || ((i==0 || i==3) && split>=0))
            throw new IllegalArgumentException("Enter a 24-hour time, e.g. 07:54");
        return time.replace(":","")+(split<0?"":" "+s.substring(split+1).trim());
    }
    static String[] values(String report) {
        String[] values=new String[LABELS.length];
        Arrays.fill(values,"UNKNOWN");
        for(String line:report.split("\\R"))
            for(int i=0;i<LABELS.length;i++)if(line.startsWith(LABELS[i]+": "))
                values[i]=line.substring(LABELS[i].length()+2).trim();
        return values;
    }
    static String apply(String report,String[] overrides) {
        StringBuilder out=new StringBuilder();
        boolean[] seen=new boolean[LABELS.length];
        String[] lines=report.split("\\R",-1);
        int end=lines.length-(report.endsWith("\n")?1:0);
        for(int n=0;n<end;n++){
            String line=lines[n];
            if(n==1)for(int i=0;i<LABELS.length;i++){
                String prefix=LABELS[i]+": ";
                if(overrides[i]!=null && Arrays.stream(lines).noneMatch(row->row.startsWith(prefix))){
                    out.append(prefix).append(overrides[i]).append('\n');
                    seen[i]=true;
                }
            }
            for(int i=0;i<LABELS.length;i++){
                String prefix=LABELS[i]+": ";
                if(line.startsWith(prefix)){
                    if(!seen[i] && overrides[i]!=null)line=prefix+overrides[i];
                    seen[i]=true;
                    break;
                }
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }
}
