/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.rel;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.apache.ignite.internal.lang.IgniteStringBuilder;
import org.apache.ignite.internal.sql.engine.QueryCancelledException;
import org.apache.ignite.internal.sql.engine.exec.ExecutionContext;
import org.apache.ignite.internal.sql.engine.exec.exp.func.AsyncTableFunction;
import org.apache.ignite.internal.sql.engine.exec.exp.func.IterableTableFunction;
import org.apache.ignite.internal.sql.engine.exec.exp.func.TableFunction;
import org.apache.ignite.internal.sql.engine.exec.exp.func.TableFunctionInstance;
import org.apache.ignite.internal.sql.engine.util.Commons;
import org.apache.ignite.sql.SqlException;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * Scan node.
 */
public class ScanNode<RowT> extends AbstractNode<RowT> implements SingleNode<RowT> {
    private final TableFunction<RowT> func;

    private TableFunctionInstance<RowT> inst;

    /** Instance of an {@link AsyncTableFunction} that is being opened, or {@code null}. */
    private @Nullable CompletableFuture<TableFunctionInstance<RowT>> opening;

    private int requested;

    private boolean inLoop;

    /**
     * Constructor for a scan that returns rows from the given iterable.
     *
     * @param ctx Execution context.
     * @param src Source iterable.
     */
    @TestOnly
    public ScanNode(ExecutionContext<RowT> ctx, Iterable<RowT> src) {
        this(ctx, new IterableTableFunction<>(context -> src));
    }

    /**
     * Constructor for a scan that returns rows produced by the given table function.
     *
     * @param ctx Execution context.
     * @param src Table function.
     */
    public ScanNode(ExecutionContext<RowT> ctx, TableFunction<RowT> src) {
        super(ctx);

        this.func = src;
    }

    /** {@inheritDoc} */
    @Override
    public void request(int rowsCnt) throws Exception {
        assert rowsCnt > 0 && requested == 0 : "rowsCnt=" + rowsCnt + ", requested=" + requested;

        onRequestReceived();

        requested = rowsCnt;

        if (!inLoop) {
            this.schedule();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void closeInternal() {
        super.closeInternal();

        Commons.closeQuiet(inst);
        inst = null;
        opening = null;
        Commons.closeQuiet(func);
    }

    /** {@inheritDoc} */
    @Override
    protected void rewindInternal() {
        Commons.closeQuiet(inst);
        inst = null;
        opening = null;
        requested = 0;
    }

    /** {@inheritDoc} */
    @Override
    public void register(List<Node<RowT>> sources) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Node<RowT> copy(ExecutionContext<RowT> context) {
        return new ScanNode<>(context, func);
    }

    /** {@inheritDoc} */
    @Override
    protected Downstream<RowT> requestDownstream(int idx) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected final void runInternal() throws Exception {
        push();
    }

    private void push() throws Exception {
        // A task scheduled before a rewind may run after it with no demand; it must not open an instance nothing reads.
        if (requested == 0) {
            return;
        }

        inLoop = true;
        try {
            if (inst == null) {
                if (func instanceof AsyncTableFunction) {
                    if (opening == null) {
                        openAsync((AsyncTableFunction<RowT>) func);
                    }

                    // The thread is free while the function starts; the callback resumes this node.
                    return;
                }

                inst = func.createInstance(context());
            }

            int processed = 0;
            while (requested > 0 && inst.hasNext()) {
                requested--;
                RowT row = inst.next();
                acquireRow(row);
                downstream().push(row);
                releaseRow(row);

                if (++processed == inBufSize && requested > 0) {
                    // allow others to do their job
                    this.schedule();

                    return;
                }
            }
        } catch (QueryCancelledException | SqlException e) {
            throw e;
        } finally {
            inLoop = false;
        }

        if (requested > 0 && !hasNext()) {
            Commons.closeQuiet(inst);
            inst = null;

            requested = 0;

            downstream().end();
        }
    }

    private void openAsync(AsyncTableFunction<RowT> asyncFunc) {
        CompletableFuture<TableFunctionInstance<RowT>> future = asyncFunc.createInstanceAsync(context());

        opening = future;

        future.whenComplete((created, err) -> context().executeSafe(() -> {
            if (opening != future) {
                // Rewound or closed while opening.
                Commons.closeQuiet(created);

                return;
            }

            opening = null;

            if (err != null) {
                onError(err instanceof CompletionException && err.getCause() != null ? err.getCause() : err);

                return;
            }

            inst = created;

            run();
        }));
    }

    @Override
    protected void dumpDebugInfo0(IgniteStringBuilder buf) {
        buf.app("class=").app(getClass().getSimpleName())
                .app(", requested=").app(requested);
    }

    private boolean hasNext() {
        try {
            return inst.hasNext();
        } catch (QueryCancelledException | SqlException e) {
            throw e;
        }
    }
}
