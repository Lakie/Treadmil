// Мінімальний доступ до UART лінку клавіатури (ADR 0001, Р3).
// Жодна функція тут не пише в порт нічого, крім того, що передав nativeWrite.
#define _GNU_SOURCE  // pipe2
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define CLASS_NAME "io/github/lakie/treadmill/serial/SerialPort"

static void throw_io(JNIEnv *env, const char *what, int err) {
    char message[256];
    snprintf(message, sizeof(message), "%s: %s (errno %d)", what, strerror(err), err);
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls != NULL) (*env)->ThrowNew(env, cls, message);
}

static speed_t baud_constant(jint baud) {
    switch (baud) {
        case 9600: return B9600;
        case 19200: return B19200;
        case 38400: return B38400;
        case 115200: return B115200;
        default: return 0;
    }
}

// Відкриває порт: raw, 8N1, без ехо, без апаратного й програмного керування потоком.
// Повертає fd або -1 (з винятком IOException).
// read_only: O_RDONLY і без скидання вхідного буфера (порт може читати й сервіс — Р7.1).
// termios налаштовуємо і тут: якщо порт ще ніхто не налаштував, у канонічному режимі read()
// чекав би кінця рядка, і зонд хибно бачив би «тишу». Налаштування ті самі, що в сервісу.
static jint native_open(JNIEnv *env, jclass clazz, jstring jpath, jint baud, jboolean read_only) {
    (void) clazz;
    speed_t speed = baud_constant(baud);
    if (speed == 0) {
        throw_io(env, "непідтримувана швидкість", EINVAL);
        return -1;
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (path == NULL) return -1;
    int fd = open(path, (read_only ? O_RDONLY : O_RDWR) | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    int open_errno = errno;
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (fd < 0) {
        throw_io(env, "open", open_errno);
        return -1;
    }
    struct termios tio;
    if (tcgetattr(fd, &tio) != 0) {
        int e = errno;
        close(fd);
        throw_io(env, "tcgetattr", e);
        return -1;
    }
    cfmakeraw(&tio);
    tio.c_cflag &= ~(CSIZE | PARENB | CSTOPB | CRTSCTS);
    tio.c_cflag |= CS8 | CLOCAL | CREAD;
    tio.c_iflag &= ~(IXON | IXOFF | IXANY);
    tio.c_cc[VMIN] = 0;
    tio.c_cc[VTIME] = 0;
    cfsetispeed(&tio, speed);
    cfsetospeed(&tio, speed);
    if (tcsetattr(fd, TCSANOW, &tio) != 0) {
        int e = errno;
        close(fd);
        throw_io(env, "tcsetattr", e);
        return -1;
    }
    // Скидаємо лише вхідний буфер (старі байти); вихідний не чіпаємо.
    if (!read_only) tcflush(fd, TCIFLUSH);
    return fd;
}

// Чекає дані до timeout_ms на fd або сигнал пробудження на wake_fd.
// Повертає кількість байтів, 0 — таймаут, -1 — пробудження (закриття). Час читання — у out_nanos[0].
static jint native_read(JNIEnv *env, jclass clazz, jint fd, jint wake_fd, jbyteArray buffer, jint timeout_ms,
                        jlongArray out_nanos) {
    (void) clazz;
    struct pollfd fds[2];
    fds[0].fd = fd;
    fds[0].events = POLLIN;
    fds[1].fd = wake_fd;
    fds[1].events = POLLIN;
    int ready;
    do {
        ready = poll(fds, 2, timeout_ms);
    } while (ready < 0 && errno == EINTR);
    if (ready < 0) {
        throw_io(env, "poll", errno);
        return 0;
    }
    if (ready == 0) return 0;
    if (fds[1].revents != 0) return -1;
    if (fds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
        throw_io(env, "poll: порт недоступний", EIO);
        return 0;
    }
    jsize capacity = (*env)->GetArrayLength(env, buffer);
    jbyte local[512];
    if (capacity > (jsize) sizeof(local)) capacity = (jsize) sizeof(local);
    ssize_t n;
    do {
        n = read(fd, local, (size_t) capacity);
    } while (n < 0 && errno == EINTR);
    int read_errno = errno;  // зберегти до будь-яких інших викликів
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    if (n < 0) {
        if (read_errno == EAGAIN || read_errno == EWOULDBLOCK) return 0;
        throw_io(env, "read", read_errno);
        return 0;
    }
    if (n > 0) (*env)->SetByteArrayRegion(env, buffer, 0, (jsize) n, local);
    jlong nanos = (jlong) ts.tv_sec * 1000000000LL + ts.tv_nsec;
    (*env)->SetLongArrayRegion(env, out_nanos, 0, 1, &nanos);
    return (jint) n;
}

static void native_write(JNIEnv *env, jclass clazz, jint fd, jbyteArray data) {
    (void) clazz;
    jsize length = (*env)->GetArrayLength(env, data);
    jbyte local[64];
    if (length > (jsize) sizeof(local)) {
        throw_io(env, "кадр задовгий", EMSGSIZE);
        return;
    }
    (*env)->GetByteArrayRegion(env, data, 0, length, local);
    jsize written = 0;
    while (written < length) {
        ssize_t n = write(fd, local + written, (size_t) (length - written));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd p = {.fd = fd, .events = POLLOUT};
                if (poll(&p, 1, 100) <= 0) {
                    throw_io(env, "write: порт не приймає дані", EAGAIN);
                    return;
                }
                continue;
            }
            throw_io(env, "write", errno);
            return;
        }
        written += (jsize) n;
    }
}

static jintArray native_wake_pipe(JNIEnv *env, jclass clazz) {
    (void) clazz;
    int fds[2];
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0) {
        throw_io(env, "pipe", errno);
        return NULL;
    }
    jintArray result = (*env)->NewIntArray(env, 2);
    if (result == NULL) {
        close(fds[0]);
        close(fds[1]);
        return NULL;
    }
    jint values[2] = {fds[0], fds[1]};
    (*env)->SetIntArrayRegion(env, result, 0, 2, values);
    return result;
}

static void native_wake(JNIEnv *env, jclass clazz, jint wake_write_fd) {
    (void) env;
    (void) clazz;
    const char b = 1;
    // Пишемо в службовий pipe, не в порт.
    ssize_t ignored = write(wake_write_fd, &b, 1);
    (void) ignored;
}

// Закриває дескриптор. У порт нічого не пишеться і вихідний буфер не скидається.
static void native_close(JNIEnv *env, jclass clazz, jint fd) {
    (void) env;
    (void) clazz;
    if (fd >= 0) close(fd);
}

static const JNINativeMethod METHODS[] = {
    {"nativeOpen", "(Ljava/lang/String;IZ)I", (void *) native_open},
    {"nativeRead", "(II[BI[J)I", (void *) native_read},
    {"nativeWrite", "(I[B)V", (void *) native_write},
    {"nativeWakePipe", "()[I", (void *) native_wake_pipe},
    {"nativeWake", "(I)V", (void *) native_wake},
    {"nativeClose", "(I)V", (void *) native_close},
};

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, CLASS_NAME);
    if (cls == NULL) return JNI_ERR;
    if ((*env)->RegisterNatives(env, cls, METHODS, sizeof(METHODS) / sizeof(METHODS[0])) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
