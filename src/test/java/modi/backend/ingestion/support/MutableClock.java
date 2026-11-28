package modi.backend.ingestion.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import modi.backend.support.time.AppTime;

/** 테스트가 앞으로 돌리는 시계. 타임아웃과 백오프를 기다리지 않고 시험한다. */
public class MutableClock extends Clock {

	public static final LocalDateTime START = LocalDateTime.of(2026, 11, 20, 12, 0);

	private volatile Instant now = START.atZone(AppTime.KST).toInstant();

	public void advance(Duration duration) {
		now = now.plus(duration);
	}

	public void set(LocalDateTime localTime) {
		now = localTime.atZone(AppTime.KST).toInstant();
	}

	public void reset() {
		now = START.atZone(AppTime.KST).toInstant();
	}

	public LocalDateTime localNow() {
		return LocalDateTime.ofInstant(now, AppTime.KST);
	}

	@Override
	public ZoneId getZone() {
		return AppTime.KST;
	}

	@Override
	public Clock withZone(ZoneId zone) {
		return this;
	}

	@Override
	public Instant instant() {
		return now;
	}
}
