#pragma once
#include "runtime/execution_callback_context.hpp"
#include <atomic>
#include <functional>
#include <optional>
#include <type_traits>
#include <utility>

namespace ores::runtime {

// One activation per object. The owner must join all users before destruction.
// The context supplies provenance only. No actor turn or guest access is granted.
// Only the producer owns publish_success(). Give consumers dispatch_handle().
template<class Body>
class OrderedHostCallback final {
    static_assert(std::is_nothrow_destructible_v<Body>);
    static_assert(std::is_same_v<std::invoke_result_t<Body&>, void>,
                  "Synchronous host bodies only");
    enum class State { waiting, ready, running, dropping, released };
    std::atomic<State> state_{State::waiting};
    const ExecutionCallbackContext context_;
    std::optional<Body> body_;

    void release() noexcept {
        body_.reset();
        state_.store(State::released, std::memory_order_release);
    }

    bool dispatch() {
        auto expected = State::ready;
        if (!state_.compare_exchange_strong(expected, State::running,
                                            std::memory_order_acq_rel)) return false;
        // Claim before entry. An exception spends the permission too.
        struct Cleanup {
            OrderedHostCallback& owner;
            ~Cleanup() { owner.release(); }
        } cleanup{*this};
        ExecutionCallbackContextScope scope(context_);
        std::invoke(*body_);
        return true;
    }

public:
    OrderedHostCallback(ExecutionCallbackContext context, Body body)
        : context_(context), body_(std::move(body)) {
        if constexpr (std::is_pointer_v<Body>) {
            if (*body_ == nullptr) throw std::invalid_argument("null host callback");
        }
        if (!valid_execution_callback_context(context_))
            throw std::invalid_argument("invalid ordered callback context");
    }

    auto dispatch_handle() & noexcept { return [this] { return dispatch(); }; }

    // Call only after observed producer success. Consumers acquire these writes.
    [[nodiscard]] bool publish_success() noexcept {
        auto expected = State::waiting;
        return state_.compare_exchange_strong(expected, State::ready,
                                               std::memory_order_release);
    }

    // Never waits for a running body. The winner of an idle close runs
    // the destructor synchronously. A running body releases even on throw.
    void retire() noexcept {
        auto observed = state_.load(std::memory_order_acquire);
        while (observed == State::waiting || observed == State::ready) {
            if (state_.compare_exchange_weak(observed, State::dropping,
                                             std::memory_order_acq_rel)) {
                release();
                return;
            }
        }
    }

    [[nodiscard]] bool released() const noexcept {
        return state_.load(std::memory_order_acquire) == State::released;
    }
};
} // namespace ores::runtime
