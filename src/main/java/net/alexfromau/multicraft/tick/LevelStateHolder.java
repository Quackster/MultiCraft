package net.alexfromau.multicraft.tick;

import org.jspecify.annotations.Nullable;

/** Implemented by {@code ServerLevel} so the mod can find its per dimension state without a map. */
public interface LevelStateHolder {
	@Nullable
	LevelState multicraft$state();

	void multicraft$setState(@Nullable LevelState state);
}
