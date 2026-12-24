// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.util.Locale;

final class CalendarShift {
    final String duration, workRange, sessionDuration, sessionRange, odometer;
    private CalendarShift(String duration,String workRange,String sessionDuration,String sessionRange,String odometer){
        this.duration=duration;this.workRange=workRange;this.sessionDuration=sessionDuration;this.sessionRange=sessionRange;this.odometer=odometer;
    }
    static CalendarShift fromDetails(String report){
        String[] f=TimeCorrections.values(report);
        String login=time(f[0]),arrival=time(f[1]),delivery=time(f[2]),logoff=time(f[3]);
        String odometer="— km";
        for(String line:report.split("\\R"))if(line.matches("Odometer: [0-9]{1,9} km")){
            odometer=line.substring("Odometer: ".length());break;
        }
        return new CalendarShift(elapsed(arrival,delivery),arrival+"-"+delivery,elapsed(login,logoff),login+"-"+logoff,odometer);
    }
    String workLine(){return duration+" "+workRange;}
    String sessionLine(){return sessionDuration+" "+sessionRange;}
    private static String elapsed(String start,String end){
        if(start.equals("—") || end.equals("—"))return "—";
        int minutes=minute(end)-minute(start);
        return minutes<0?"—":String.format(Locale.ROOT,"%02d%02d",minutes/60,minutes%60);
    }
    private static String time(String value){
        String t=value.split(" ",2)[0];
        return t.matches("(?:[01][0-9]|2[0-3]):?[0-5][0-9]")?t.replace(":",""):"—";
    }
    private static int minute(String t){
        return Integer.parseInt(t.substring(0,2))*60+Integer.parseInt(t.substring(2));
    }
}
