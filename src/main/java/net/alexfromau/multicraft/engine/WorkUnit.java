package net.alexfromau.multicraft.engine;

/**
 * One unit of tick work. Implementations are expected to be confined: everything they touch
 * must either be inside their own {@link TickContext} envelope or routed through a guard.
 */
@FunctionalInterface
public interface WorkUnit {
	void run() throws Throwable;
}
