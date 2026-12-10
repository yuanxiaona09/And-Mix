package dev.amautomix.diagnostics;
import java.util.*;

/** Collect every default beat recipe before choosing; unresolved inputs are not rejections. */
final class TahoeBeatRanking<T> {
    record Winner<T>(int style, double score, T value) {}
    record Snapshot<T>(int style, boolean complete, boolean missing, long evaluated, Winner<T> winner) {}
    record Selection<T>(boolean pending, Winner<T> winner) {}
    private final LinkedHashMap<Integer,State<T>> states=new LinkedHashMap<>();
    private static final class State<T> {
        boolean complete,missing; long evaluated; Winner<T> winner;
    }
    TahoeBeatRanking() {
        for(var key:TahoeStyleCatalog.DEFAULTS)
            if(key.algorithm()==TahoePolicySelector.Algorithm.BEAT_MATCHED) states.put(key.style(),new State<>());
    }
    private State<T> state(int style) {
        var state=states.get(style);
        if(state==null)throw new IllegalArgumentException("Unknown beat style");
        return state;
    }
    void offer(int style,double score,T value) {
        var state=state(style);
        if(state.complete)throw new IllegalStateException("Recipe enumeration already closed");
        state.evaluated++;
        if(Double.isFinite(score) && score>0 && (state.winner==null || score>state.winner.score()))
            state.winner=new Winner<>(style,score,Objects.requireNonNull(value));
    }
    /** Called for every prepared candidate before scoring/ranking. Unknown
     * placement must retain pending even if another candidate has a score. */
    boolean acceptPlacement(int style, TahoePolicySelector.Admission placement) {
        Objects.requireNonNull(placement);
        if (state(style).complete) throw new IllegalStateException("Recipe enumeration already closed");
        if (placement == TahoePolicySelector.Admission.ELIGIBLE) return true;
        if (placement == TahoePolicySelector.Admission.UNKNOWN) missing(style);
        else offer(style, 0, null);
        return false;
    }
    void missing(int style) { state(style).missing=true; }
    void complete(int style) { state(style).complete=true; }
    List<Snapshot<T>> snapshots() {
        var result=new ArrayList<Snapshot<T>>();
        states.forEach((style,state)->result.add(new Snapshot<>(style,state.complete,state.missing,state.evaluated,state.winner)));
        return List.copyOf(result);
    }
    Selection<T> select() {
        Winner<T> best=null;boolean pending=false;
        for(var state:states.values()) {
            pending|=!state.complete||state.missing;
            if(state.winner!=null && (best==null || state.winner.score()>best.score()))best=state.winner;
        }
        return new Selection<>(pending,pending?null:best);
    }
}
