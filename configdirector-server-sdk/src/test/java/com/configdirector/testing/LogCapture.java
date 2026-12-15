package com.configdirector.testing;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

public final class LogCapture {

  private final Logger logger;
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  public LogCapture(Class<?> loggerOwner) {
    this.logger = (Logger) LoggerFactory.getLogger(loggerOwner);
  }

  public void start() {
    appender.start();
    logger.addAppender(appender);
  }

  public void stop() {
    logger.detachAppender(appender);
    appender.stop();
  }

  public List<String> errors() {
    return messagesAt(Level.ERROR);
  }

  public List<String> warnings() {
    return messagesAt(Level.WARN);
  }

  public List<String> causesOfErrors() {
    synchronized (appender) {
      return appender.list.stream()
          .filter(event -> event.getLevel() == Level.ERROR && event.getThrowableProxy() != null)
          .map(event -> event.getThrowableProxy().getMessage())
          .toList();
    }
  }

  private List<String> messagesAt(Level level) {
    synchronized (appender) {
      return appender.list.stream()
          .filter(event -> event.getLevel() == level)
          .map(ILoggingEvent::getFormattedMessage)
          .toList();
    }
  }
}
