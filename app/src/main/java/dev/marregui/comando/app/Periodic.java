package dev.marregui.comando.app;

/**
 * A task run again and again by a scheduled executor, which cancels every later run once one ends in an exception: a
 * run that fails with an unchecked exception is logged instead, and the next one still comes. A failure that repeats
 * run after run is logged once, at its first run, and again only after a run that went well or failed otherwise. An
 * {@link Error} is logged and ends the task.
 */
final class Periodic implements Runnable {

    private static final System.Logger LOG = System.getLogger(Periodic.class.getName());

    private final String name;
    private final Runnable task;
    /** The failure of the last run, empty when it went well; the executor runs one at a time, each seeing the last. */
    private String failure = "";

    private Periodic(final String name, final Runnable task) {
        this.name = name;
        this.task = task;
    }

    @Override
    public void run() {
        try {
            task.run();
            failure = "";
        } catch (final RuntimeException e) {
            final String now = e.toString();
            if (!now.equals(failure)) {
                failure = now;
                LOG.log(System.Logger.Level.WARNING,
                        "a periodic task failed, its next run still comes [task=" + name + ']', e);
            }
        } catch (final Error e) {
            LOG.log(System.Logger.Level.ERROR, "a periodic task failed and ends [task=" + name + ']', e);
            throw e;
        }
    }

    /** {@code task} as a scheduled executor may run it for good; {@code name} says in the log which one failed. */
    static Runnable guarded(final String name, final Runnable task) {
        return new Periodic(name, task);
    }
}
