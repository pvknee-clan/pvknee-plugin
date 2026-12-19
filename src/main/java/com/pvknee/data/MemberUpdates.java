package com.pvknee.data;

import com.pvknee.blocks.Times;
import java.time.Duration;
import java.time.Instant;
import lombok.Data;

/**
 * When the clan script last updated active members on Wise Old Man, and how often it does.
 */
@Data
public class MemberUpdates
{
	/** Null until the script's first run. */
	private String lastRunAt;
	private int everyMinutes;

	/**
	 * When the script's next run is due; null if it hasn't run yet or the interval is unknown.
	 */
	public Instant nextRunAt()
	{
		Instant last = Times.parse(lastRunAt);
		return last == null || everyMinutes <= 0 ? null : last.plus(Duration.ofMinutes(everyMinutes));
	}
}
