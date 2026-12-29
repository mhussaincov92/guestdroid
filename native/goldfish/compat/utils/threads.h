#pragma once

#include <mutex>

namespace android {

class Mutex {
public:
    class Autolock {
    public:
        explicit Autolock(Mutex &mutex) : m_mutex(mutex) {
            m_mutex.lock();
        }

        ~Autolock() {
            m_mutex.unlock();
        }

        Autolock(const Autolock &) = delete;
        Autolock &operator=(const Autolock &) = delete;

    private:
        Mutex &m_mutex;
    };

    Mutex() = default;
    ~Mutex() = default;

    Mutex(const Mutex &) = delete;
    Mutex &operator=(const Mutex &) = delete;

    int lock() {
        m_mutex.lock();
        return 0;
    }

    int unlock() {
        m_mutex.unlock();
        return 0;
    }

private:
    std::mutex m_mutex;
};

}  // namespace android
