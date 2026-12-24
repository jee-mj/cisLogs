// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

/** UI-thread handoff for an Android document-picker result while protected storage opens. */
final class PickerResumeState<T> {
    static final class Result<T> {
        final int request,status;final T value;
        Result(int request,int status,T value){this.request=request;this.status=status;this.value=value;}
    }
    private Result<T> pending;
    void defer(int request,int status,T value){pending=new Result<>(request,status,value);}
    Result<T> snapshot(){return pending;}
    Result<T> take(boolean archiveReady,boolean busy){
        if(!archiveReady||busy)return null;
        Result<T> result=pending;pending=null;return result;
    }
    static boolean validStageToken(String token){
        return token!=null&&token.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    }
    static String retainedFilename(String token){return validStageToken(token)?token+".seal":null;}
}
