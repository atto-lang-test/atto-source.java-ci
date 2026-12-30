#pragma once
#include "runtime/actor.hpp"
#include "shared/state_machine_v1/typed.hpp"
#include "compiler/source_utf8.hpp"
#include <array>
#include <string_view>

namespace oresforge::runtime {
// Trusted local controller for one prechecked straight-line program. Only the
// owner may hold this controller. Give senders a Grant, never the controller.
// The mailbox must outlive the session. No callbacks under the generation lock.
class MachineSessionV1 final {
  struct Identity {};
  struct Ticket { bool revoked = false; };
 public:
  class Grant {
    friend class MachineSessionV1;
    std::shared_ptr<const Identity> identity;
    std::shared_ptr<Ticket> ticket;
    std::size_t revision;
    Grant(std::shared_ptr<const Identity> id,std::size_t rev)
      : identity(std::move(id)),ticket(std::make_shared<Ticket>()),revision(rev) {}
   public:
    Grant(const Grant&) = default;
    Grant& operator=(const Grant&) = default;
  };
 private:
  using Plan = atto::state_machine_v1::TypedProgram;
  Mailbox& mailbox;
  const ActorRef owner;
  using Arguments = std::array<std::int64_t,4>;
  static Arguments snapshot(std::span<const std::int64_t> args) {
    Arguments copy{};
    if (args.size()>copy.size()) throw std::invalid_argument("session arity");
    std::copy(args.begin(),args.end(),copy.begin());
    return copy;
  }
  const Arguments arguments;
  const Plan plan;
  const std::shared_ptr<const Identity> identity = std::make_shared<Identity>();

  std::size_t revision = 0;
  static Plan checked(std::string_view source_text,std::span<const std::int64_t> args) {
    source::validate_utf8(source_text);
    auto ir=atto::state_machine_v1::ProgramParser(source_text).parse();
    if (args.size()!=ir.parameters.size()) throw std::invalid_argument("session arity");
    if (!ir.decisions.empty()) {
      auto index=ir.decisions.size()-1;
      for (;;) {
        auto& node=ir.decisions.at(index);
        if (node.condition==atto::state_machine_v1::no_owner) {
          ir.owners=std::move(node.owners);
          ir.result_parameter=node.result;
          ir.transition=std::move(node.transition);
          break;
        }
        index=args[node.condition]==0 ? node.zero : node.nonzero;
      }
      ir.decisions.clear();
    } else if (ir.condition!=atto::state_machine_v1::no_owner && args[ir.condition]!=0) {
      ir.owners=std::move(ir.else_owners);
      ir.result_parameter=ir.else_result;
    }
    return ir;
  }
 public:
  MachineSessionV1(Mailbox& box,const ActorRef& authority,std::string_view source_text,
                   std::span<const std::int64_t> args)
    : mailbox(box),owner(authority),arguments(snapshot(args)),
      plan(checked(source_text,std::span(arguments).first(args.size()))) {
    if (!box.authorizes(owner))
      throw std::invalid_argument("invalid session inputs");
  }
  MachineSessionV1(const MachineSessionV1&) = delete;
  MachineSessionV1& operator=(const MachineSessionV1&) = delete;

  // A grant authorizes only this session's next edge at the current revision.
  Grant issue(std::string_view operation) const {
    auto lock=mailbox.lock_authorized(owner,owner);
    if (revision+1>=plan.owners.size()) throw std::logic_error("terminal state");
    // The immutable plan and revision identify one operation. A rejected pay
    // must never silently turn a payment authorization into a cancellation.
    if (plan.owners[revision+1].operation.text!=operation)
      throw std::invalid_argument("operation does not match next transition");
    return Grant(identity,revision);
  }
  void revoke(const Grant& grant) {
    auto lock=mailbox.lock_authorized(owner,owner);
    if (grant.identity==identity) grant.ticket->revoked=true;
  }
  bool advance(const ActorRef& caller,const Grant& grant,std::string_view destination) {
    auto lock=mailbox.lock_authorized(owner,caller);
    if (grant.identity!=identity || grant.revision!=revision || grant.ticket->revoked ||
        revision+1>=plan.owners.size()) return false;
    const auto& next=plan.owners[revision+1];
    if (next.predecessor!=revision || next.operation.text!=destination)
      return false;
    // Slots and payloads are immutable. This index publishes the entire successor.
    ++revision;
    return true;
  }
  std::optional<std::int64_t> result() const {
    auto lock=mailbox.lock_authorized(owner,owner);
    if (revision+1!=plan.owners.size()) return std::nullopt;
    return arguments[plan.result_parameter];
  }
};
}
