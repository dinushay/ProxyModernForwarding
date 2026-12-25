package dev.fabricmodernforwarding.util;

import java.lang.reflect.Method;
import java.util.logging.Level;

/**
 * Runtime-adaptive logger that uses SLF4J (Minecraft 1.18.2+), falls back to Log4j2 (Minecraft 1.14-1.18.1),
 * and finally falls back to {@link java.util.logging.Logger} so the mod has zero hard logging API linkage.
 */
public final class ModLogger {
    private static final String LOGGER_NAME = "FabricModernForwarding";
    private static volatile boolean debugEnabled = false;

    private static final Backend BACKEND = createBackend();

    private ModLogger() {
    }

    public static void setDebugEnabled(boolean enabled) {
        debugEnabled = enabled;
    }

    public static boolean isDebugEnabled() {
        return debugEnabled;
    }

    public static void info(String message) {
        BACKEND.info(message);
    }

    public static void warn(String message) {
        BACKEND.warn(message);
    }

    public static void error(String message) {
        BACKEND.error(message, null);
    }

    public static void error(String message, Throwable throwable) {
        BACKEND.error(message, throwable);
    }

    public static void debug(String message) {
        if (debugEnabled) {
            BACKEND.info("[DEBUG] " + message);
        }
    }

    private interface Backend {
        void info(String message);

        void warn(String message);

        void error(String message, Throwable throwable);
    }

    private static Backend createBackend() {
        try {
            return new Slf4jBackend();
        } catch (Throwable ignored) {
            // SLF4J not present (e.g., MC 1.14 - 1.18.1)
        }
        try {
            return new Log4jBackend();
        } catch (Throwable ignored) {
            // Log4j2 not present
        }
        return new JulBackend();
    }

    private static final class Slf4jBackend implements Backend {
        private final Object logger;
        private final Method infoMethod;
        private final Method warnMethod;
        private final Method errorMethod;
        private final Method errorThrowableMethod;

        Slf4jBackend() throws Exception {
            Class<?> factoryClass = Class.forName("org.slf4j.LoggerFactory");
            Class<?> loggerClass = Class.forName("org.slf4j.Logger");
            Method getLogger = factoryClass.getMethod("getLogger", String.class);
            this.logger = getLogger.invoke(null, LOGGER_NAME);
            this.infoMethod = loggerClass.getMethod("info", String.class);
            this.warnMethod = loggerClass.getMethod("warn", String.class);
            this.errorMethod = loggerClass.getMethod("error", String.class);
            this.errorThrowableMethod = loggerClass.getMethod("error", String.class, Throwable.class);
        }

        @Override
        public void info(String message) {
            invoke(infoMethod, message);
        }

        @Override
        public void warn(String message) {
            invoke(warnMethod, message);
        }

        @Override
        public void error(String message, Throwable throwable) {
            try {
                if (throwable == null) {
                    errorMethod.invoke(logger, message);
                } else {
                    errorThrowableMethod.invoke(logger, message, throwable);
                }
            } catch (Throwable ignored) {
                System.err.println("[" + LOGGER_NAME + "] " + message);
                if (throwable != null) {
                    throwable.printStackTrace(System.err);
                }
            }
        }

        private void invoke(Method method, String message) {
            try {
                method.invoke(logger, message);
            } catch (Throwable ignored) {
                System.out.println("[" + LOGGER_NAME + "] " + message);
            }
        }
    }

    private static final class Log4jBackend implements Backend {
        private final Object logger;
        private final Method infoMethod;
        private final Method warnMethod;
        private final Method errorMethod;
        private final Method errorThrowableMethod;

        Log4jBackend() throws Exception {
            Class<?> managerClass = Class.forName("org.apache.logging.log4j.LogManager");
            Class<?> loggerClass = Class.forName("org.apache.logging.log4j.Logger");
            Method getLogger = managerClass.getMethod("getLogger", String.class);
            this.logger = getLogger.invoke(null, LOGGER_NAME);
            this.infoMethod = loggerClass.getMethod("info", String.class);
            this.warnMethod = loggerClass.getMethod("warn", String.class);
            this.errorMethod = loggerClass.getMethod("error", String.class);
            this.errorThrowableMethod = loggerClass.getMethod("error", String.class, Throwable.class);
        }

        @Override
        public void info(String message) {
            invoke(infoMethod, message);
        }

        @Override
        public void warn(String message) {
            invoke(warnMethod, message);
        }

        @Override
        public void error(String message, Throwable throwable) {
            try {
                if (throwable == null) {
                    errorMethod.invoke(logger, message);
                } else {
                    errorThrowableMethod.invoke(logger, message, throwable);
                }
            } catch (Throwable ignored) {
                System.err.println("[" + LOGGER_NAME + "] " + message);
                if (throwable != null) {
                    throwable.printStackTrace(System.err);
                }
            }
        }

        private void invoke(Method method, String message) {
            try {
                method.invoke(logger, message);
            } catch (Throwable ignored) {
                System.out.println("[" + LOGGER_NAME + "] " + message);
            }
        }
    }

    private static final class JulBackend implements Backend {
        private final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LOGGER_NAME);

        @Override
        public void info(String message) {
            logger.log(Level.INFO, message);
        }

        @Override
        public void warn(String message) {
            logger.log(Level.WARNING, message);
        }

        @Override
        public void error(String message, Throwable throwable) {
            if (throwable == null) {
                logger.log(Level.SEVERE, message);
            } else {
                logger.log(Level.SEVERE, message, throwable);
            }
        }
    }
}
