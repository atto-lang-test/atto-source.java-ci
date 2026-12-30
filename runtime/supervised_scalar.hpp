#pragma once
#include "runtime/scalar_actor.hpp"

namespace oresforge::runtime {
// Closed one-shot profile. The trusted host supplies the workers supervisor.
int run_supervised_scalar(ScalarActor::FramedInitializer, ScalarActor::FramedHandler,
                          std::int64_t input, bool serial, unsigned children,
                          unsigned capacity = 2);
}
