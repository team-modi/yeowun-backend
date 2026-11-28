package modi.backend.ingestion.notification.domain;

/** 슬랙 알림 포트. 웹훅이 없으면 로그만 남기는 구현을 쓴다. */
public interface SlackSender {

	void send(String text);
}
