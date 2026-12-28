package dev.marregui.comando.db;

import java.util.concurrent.Executor;

import dev.marregui.comando.core.loop.Threads;

/**
 * Runs each login of the PostgreSQL driver on a virtual thread of its own, in place of the platform thread the driver
 * makes. The driver interrupts a login it gives up on, at its {@code loginTimeout} or as its caller is interrupted. A
 * blocking connect or read on a virtual thread ends at an interrupt and closes its socket; on a platform thread it goes
 * on until the server ends it.
 *
 * <p>Public, with its default constructor, as the driver makes it from the name in its property
 * {@code connectExecutor}.</p>
 */
public final class LoginThread implements Executor {

    @Override
    public void execute(final Runnable login) {
        Threads.fork("db-login", login);
    }
}
