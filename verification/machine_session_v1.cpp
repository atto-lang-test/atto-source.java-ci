#include "runtime/MachineSessionV1.hpp"
#include "compiler/source_input.hpp"
#include <atomic>
#include <filesystem>
#include <iostream>
#include <thread>
using namespace oresforge::runtime;
static void require(bool ok) { if (!ok) throw std::logic_error("session check failed"); }
template<class F> void stale(F f) {
  try { f(); } catch (const std::runtime_error&) { return; }
  throw std::logic_error("expected stale authority");
}
template<class F> void denied(F f) {
  try { f(); } catch (const std::invalid_argument&) { return; }
  throw std::logic_error("expected grant denial");
}
int main(int argc,char** argv) {
  require(argc==2);
  const auto source=read_regular_source(argv[1],65536,"limit");
  const std::array<std::int64_t,3> args{17,42,99};
  Mailbox box(11),foreign(11);
  const auto ref=box.ref();
  const auto directory=std::filesystem::path(argv[1]).parent_path();
  const auto named=read_regular_source((directory/"named.atto").string().c_str(),65536,"limit");
  MachineSessionV1 order(box,ref,named,args);
  denied([&]{(void)order.issue("ship");});
  denied([&]{(void)order.issue("Paid");});
  const auto pay=order.issue("pay");
  require(!order.advance(ref,pay,"Paid"));
  require(!order.result() && order.advance(ref,pay,"pay"));
  require(!order.advance(ref,pay,"ship"));
  require(order.advance(ref,order.issue("ship"),"ship") && order.result()==42);
  const auto join=read_regular_source((directory/"join.atto").string().c_str(),65536,"limit");
  const auto joined=atto::state_machine_v1::ProgramParser(join).parse();
  require(joined.join && joined.join->inputs.size()==2 && joined.join->binding.text=="paid");
  for (const auto decision : {0,1}) {
    const std::array<std::int64_t,3> values{17,decision,99};
    MachineSessionV1 path(box,ref,join,values);
    const auto op=decision ? "pay_cash" : "pay_card";
    const auto other=decision ? "pay_card" : "pay_cash";
    denied([&]{ (void)path.issue(other); });
    denied([&]{ (void)path.issue("ship"); });
    const auto grant=path.issue(op);
    require(!path.advance(ref,grant,other));
    require(path.advance(ref,grant,op) && !path.result());
    require(!path.advance(ref,grant,"ship"));
    const auto shipment=path.issue("ship");
    require(path.advance(ref,shipment,"ship"));
    require(!path.advance(ref,shipment,"ship"));
    require(path.result()==(decision ? 99 : 17));
  }
  const auto nested=read_regular_source((directory/"nested.atto").string().c_str(),65536,"limit");
  const auto tree=atto::state_machine_v1::ProgramParser(nested).parse();
  require(tree.decisions.size()==5 && tree.decisions.back().condition==1);
  for (const auto receipt : {0,17}) for (const auto decision : {0,7}) {
    std::array<std::int64_t,3> values{receipt,decision,99};
    MachineSessionV1 path(box,ref,nested,values);
    values.fill(0);
    const std::string_view expected=!decision ? "pay" : (!receipt ? "defer_order" : "cancel");
    for (auto op:{"pay","defer_order","cancel"})
      if (expected!=op) denied([&]{ (void)path.issue(op); });
    const auto grant=path.issue(expected);
    require(path.advance(ref,grant,expected));
    require(!path.advance(ref,grant,expected));
    require(path.result()==(!decision ? receipt : (!receipt ? decision : 99)));
  }
  const auto branch=read_regular_source((directory/"branch.atto").string().c_str(),65536,"limit");
  for (const auto decision : {0,1}) {
    const std::array<std::int64_t,3> values{17,decision,99};
    MachineSessionV1 path(box,ref,branch,values);
    const auto step=path.issue(decision ? "cancel" : "pay");
    require(!path.advance(ref,step,decision ? "pay" : "cancel"));
    require(!path.result());
    require(path.advance(ref,step,decision ? "cancel" : "pay"));
    require(path.result()==(decision ? 99 : 17));
  }
  const auto recover=read_regular_source((directory/"recover.atto").string().c_str(),65536,"limit");
  const auto failure=read_regular_source((directory/"typed_failure.atto").string().c_str(),65536,"limit");
  const auto result=read_regular_source((directory/"result.atto").string().c_str(),65536,"limit");
  const auto ir=atto::state_machine_v1::ProgramParser(result).parse();
  require(ir.transition && ir.transition->binding && ir.transition->binding->text=="attempt");
  require(ir.transition->operation.text=="pay" && ir.transition->original==0 && ir.transition->successor==1);
  require(ir.owners.at(ir.transition->original).binding.text=="original");
  require(ir.else_owners.at(ir.transition->successor).binding.text=="paid");
  const auto custom=read_regular_source((directory/"error.atto").string().c_str(),65536,"limit");
  const auto typed=atto::state_machine_v1::ProgramParser(custom).parse();
  require(typed.transition && typed.failure && typed.failure->text=="failure");
  const auto& error=typed.transition->error;
  require(error.type.text=="PaymentError" && error.variant.text=="Declined");
  require(error.slots.size()==1);
  require(error.slots.at(0).field.type.text=="ReasonCode" && error.slots.at(0).field.name.text=="code");
  require(error.slots.at(0).parameter==2 && typed.condition==1 && typed.else_result==0);
  const auto multi=read_regular_source((directory/"multi_error.atto").string().c_str(),65536,"limit");
  const auto parsed=atto::state_machine_v1::ProgramParser(multi).parse();
  const auto& slots=parsed.transition.value().error.slots;
  require(slots.size()==2 && slots[0].parameter==2 && slots[1].parameter==0);
  require(slots[0].field.name.text=="code" && slots[1].field.name.text=="requested");
  const auto forward=read_regular_source((directory/"forward.atto").string().c_str(),65536,"limit");
  const auto moved=atto::state_machine_v1::ProgramParser(forward).parse();
  const auto& transfers=moved.transition.value().transfers;
  require(transfers.size()==1 && transfers.front().text=="forwarded");
  require(moved.owners.size()==parsed.owners.size() && moved.else_owners.size()==parsed.else_owners.size());
  const auto relay=read_regular_source((directory/"relay.atto").string().c_str(),65536,"limit");
  const auto relayed=atto::state_machine_v1::ProgramParser(relay).parse();
  const auto& calls=relayed.transition.value().calls;
  require(calls.size()==1 && calls.at(0).text=="relay");
  require(relayed.owners.size()==moved.owners.size() && relayed.else_owners.size()==moved.else_owners.size());
  const auto settle=read_regular_source((directory/"settle.atto").string().c_str(),65536,"limit");
  const auto settled=atto::state_machine_v1::ProgramParser(settle).parse();
  require(settled.transition.value().consumer.value().text=="settle");
  require(settled.transition->calls.at(0).text=="relay");
  require(settled.owners.size()==moved.owners.size() && settled.else_owners.size()==moved.else_owners.size());
  for (const auto receipt : {0,42,-1}) {
    std::array<std::int64_t,3> values{17,receipt,99};
    MachineSessionV1 declined(box,ref,multi,values);
    const auto operation=receipt ? "pay" : "cancel";
    MachineSessionV1 consumer(box,ref,settle,values);
    denied([&]{(void)consumer.issue(receipt ? "cancel" : "pay");});
    const auto permission2=consumer.issue(operation);
    require(!consumer.result());
    require(consumer.advance(ref,permission2,operation));
    require(!consumer.advance(ref,permission2,operation));
    require(consumer.result()==(receipt ? receipt : 17));
    MachineSessionV1 through_call(box,ref,relay,values);
    const auto once=through_call.issue(operation);
    require(through_call.advance(ref,once,operation));
    require(!through_call.advance(ref,once,operation));
    require(through_call.result()==(receipt ? receipt : 17));
    MachineSessionV1 forwarded(box,ref,forward,values);
    const auto token2=forwarded.issue(operation);
    require(!declined.advance(ref,token2,operation));
    require(forwarded.advance(ref,token2,operation));
    require(!forwarded.advance(ref,token2,operation));
    require(forwarded.result()==(receipt ? receipt : 17));
    auto grant=declined.issue(operation);
    declined.revoke(grant);
    require(!declined.advance(ref,grant,operation) && !declined.result());
    require(declined.advance(ref,declined.issue(operation),operation));
    require(declined.result()==(receipt ? receipt : 17));
    MachineSessionV1 payment(box,ref,custom,values);
    denied([&]{(void)payment.issue(receipt ? "cancel" : "pay");});
    const auto scope=payment.issue(receipt ? "pay" : "cancel");
    require(!payment.advance(ref,scope,receipt ? "cancel" : "pay"));
    require(!payment.result());
    require(payment.advance(ref,scope,receipt ? "pay" : "cancel"));
    require(payment.result()==(receipt ? 17 : 99));
    MachineSessionV1 linear(box,ref,result,values);
    denied([&]{(void)linear.issue(receipt ? "cancel" : "pay");});
    require(!linear.result());
    auto permission=linear.issue(receipt ? "pay" : "cancel");
    require(linear.advance(ref,permission,receipt ? "pay" : "cancel"));
    require(linear.result()==(receipt ? 17 : 0));
    MachineSessionV1 guarded(box,ref,failure,values);
    values[1]=receipt ? 0 : 42;
    const auto token=guarded.issue(receipt ? "pay" : "cancel");
    require(!guarded.advance(ref,token,receipt ? "cancel" : "pay"));
    require(guarded.advance(ref,token,receipt ? "pay" : "cancel"));
    require(guarded.result()==receipt);
    values[1]=receipt;
    MachineSessionV1 attempt(box,ref,recover,values);
    const auto step=attempt.issue(receipt ? "pay" : "cancel");
    require(!attempt.advance(ref,step,receipt ? "cancel" : "pay"));
    require(!attempt.result());
    require(attempt.advance(ref,step,receipt ? "pay" : "cancel"));
    require(attempt.result()==(receipt ? receipt : 17));
    require(!attempt.advance(ref,step,receipt ? "pay" : "cancel"));
  }
  for (int i=0; i<100; ++i) {
    MachineSessionV1 session(box,ref,source,args),other(box,ref,source,args);
    const auto grant=session.issue("Paid"),copy=grant;
    require(!other.advance(ref,grant,"Paid"));
    require(!session.advance(ref,grant,"Cancelled"));
    stale([&]{session.advance(foreign.ref(),grant,"Paid");});
    session.revoke(grant);
    require(!session.advance(ref,copy,"Paid"));
    const auto a=session.issue("Paid"),b=session.issue("Paid");
    std::atomic<int> wins{0};
    auto compete=[&](auto token){if(session.advance(ref,token,"Paid")) ++wins;};
    std::thread left(compete,a),right(compete,b);
    left.join(); right.join();
    require(wins==1 && !session.result());
    require(!session.advance(ref,a,"Shipped") && !session.advance(ref,b,"Shipped"));
    const auto ship=session.issue("Shipped");
    require(session.advance(ref,ship,"Shipped") && session.result()==42);
    require(!session.advance(ref,ship,"Shipped"));
    bool terminal=false;
    try { (void)session.issue("Paid"); } catch(const std::logic_error&) { terminal=true; }
    require(terminal);
  }
  MachineSessionV1 old(box,ref,source,args);
  const auto token=old.issue("Paid");
  const auto fresh=box.restart();
  stale([&]{old.advance(fresh,token,"Paid");});
  MachineSessionV1 next(box,fresh,source,args);
  require(!next.advance(fresh,token,"Paid"));
  box.close();
  stale([&]{(void)next.issue("Paid");});
  std::cout<<"100 competing grant pairs and lifecycle controls passed\n";
}
