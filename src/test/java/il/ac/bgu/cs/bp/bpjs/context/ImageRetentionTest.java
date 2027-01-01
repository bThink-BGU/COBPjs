package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.Optional;
import java.util.Set;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The engine keeps an image only as long as something else does, unless it handed out an id for it. */
class ImageRetentionTest {

    private static final int EVENTS = 3000;

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    /** Holds the images of a run weakly, and asks for the id of one of them. */
    private static final class ImageWatcher extends SimpleEventSelectionStrategy {
        private final BProgram bprog;
        private int selections;
        private WeakReference<ContextImage> early;
        private WeakReference<ContextImage> withId;
        private WeakReference<ContextImage> last;
        private long id;

        private ImageWatcher(BProgram bprog) {
            this.bprog = bprog;
        }

        @Override
        public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectableEvents) {
            ContextImage image = (ContextImage) bpss.getDataStore().get(ContextBProgram.STORE_KEY);
            if (selections == 1) {
                early = new WeakReference<>(image);
            } else if (selections == 2) {
                withId = new WeakReference<>(image);
                id = ContextBProgram.engineOf(bprog).idOf(image);
            }
            last = new WeakReference<>(image);
            selections++;
            return super.select(bpss, selectableEvents);
        }
    }

    private static void collectGarbage(WeakReference<?> reference) {
        for (int i = 0; i < 50 && reference.get() != null; i++) {
            System.gc();
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void aRunDoesNotKeepTheImagesItLeftBehind() {
        BProgram bprog = program(
                "ctx.schema(`CREATE TABLE counter(id INT PRIMARY KEY, n INT)`)",
                "for (let i = 0; i < 100; i++) ctx.populate('counter', [{id: i, n: 0}])",
                "ctx.effect('tick', `UPDATE counter SET n = n + 1 WHERE id = MOD(:i, 100)`)",
                "bthread('ticker', function () {",
                "  for (var i = 0; i < " + EVENTS + "; i++) sync({request: Event('tick', {i: i})})",
                "})");
        ImageWatcher watcher = bprog.setEventSelectionStrategy(new ImageWatcher(bprog));

        assertEquals(EVENTS, run(bprog).size());
        collectGarbage(watcher.early);

        assertNull(watcher.early.get(), "an image without an id is still held");
        assertNotNull(watcher.last.get(), "the current image was dropped");
        ContextImage kept = ContextBProgram.engineOf(bprog).byId(watcher.id);
        assertNotNull(kept);
        assertSame(kept, watcher.withId.get());
        assertSame(kept, ContextBProgram.engineOf(bprog).adopt(kept.with(Set.of())));
    }
}
