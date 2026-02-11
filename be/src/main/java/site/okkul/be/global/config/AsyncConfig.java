package site.okkul.be.global.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import site.okkul.be.global.exception.BusinessException;
import site.okkul.be.global.exception.SystemException;
import site.okkul.be.infra.alarm.AlarmService;

import java.util.concurrent.Executor; // Executor import 추가

@Slf4j
@EnableAsync
@Configuration
@RequiredArgsConstructor
public class AsyncConfig implements AsyncConfigurer {
	private final AlarmService alarmService;

    @Override
    @Bean(name = "feedbackAsyncExecutor") // Executor 빈으로 등록하고 이름을 부여합니다.
    public Executor getAsyncExecutor() { // getAsyncExecutor() 메서드 오버라이드
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(50); // 기본 스레드 수
        executor.setMaxPoolSize(200); // 최대 스레드 수
        executor.setQueueCapacity(100); // 큐 용량
        executor.setThreadNamePrefix("AsyncExecutor-"); // 스레드 이름 접두사
        executor.initialize();
        return executor;
    }

	@Override
	public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
		return (ex, method, params) -> {
			log.error("Async Error in method: {}, params: {}", method.getName(), params);

			log.error("error", ex);

			// 여기서 알람 발송!
			if (ex instanceof SystemException systemException) {
				log.error("{}\n{}", systemException.getTitle(), systemException.getMessage());
				alarmService.sendMessage("🚨 [비동기] 시스템 장애", systemException.getTitle(), systemException.getMessage());
			} else if (ex instanceof BusinessException businessException) {
				log.error("{} - {}", businessException.getErrorCode().getCode(), businessException.getErrorCode().getMessage());
			}
		};
	}
}
