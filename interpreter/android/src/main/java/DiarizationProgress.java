package app.interpreter.bili;

import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function3;
import kotlin.Unit;

/** sherpa-onnx JNI looks up invoke(IIJ)Ljava/lang/Integer; by its exact descriptor.
 * A desugared Kotlin lambda only supplies the erased Function3 bridge on Android. */
public final class DiarizationProgress implements Function3<Integer, Integer, Long, Integer> {
    private final Function0<Boolean> cancelled;
    private final Function1<Integer, Unit> progress;

    public DiarizationProgress(Function0<Boolean> cancelled, Function1<Integer, Unit> progress) {
        this.cancelled = cancelled;
        this.progress = progress;
    }

    public Integer invoke(int processed, int total, long arg) {
        if (cancelled.invoke()) return 1;
        if (total > 0) progress.invoke((int) Math.max(0L, Math.min(100L, processed * 100L / total)));
        return 0;
    }

    @Override public Integer invoke(Integer processed, Integer total, Long arg) {
        return invoke(processed.intValue(), total.intValue(), arg.longValue());
    }
}
