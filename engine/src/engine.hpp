// Multi-symbol engine and its line protocol.
//
// Input, one command per line:
//   N <id> <symbol> <B|S> <L|M|I|F> <price_ticks> <qty> <trader>   new order
//   C <id>                                                        cancel
//   D <symbol> <depth>                                            depth snapshot
//   T                                                             stats
//   Q                                                             quit
// Output: one JSON object per line, and every command ends with
//   {"t":"done","seq":N,"ns":<engine nanoseconds spent>}
#pragma once

#include <memory>
#include <ostream>
#include <sstream>
#include <string>
#include <unordered_map>

#include "order_book.hpp"

namespace bourse {

class Engine {
public:
    // Returns false when the command was Q.
    bool handle(const std::string& line, std::ostream& out);

private:
    void on_new(std::istringstream& in, std::ostream& out);
    void on_cancel(std::istringstream& in, std::ostream& out);
    void on_depth(std::istringstream& in, std::ostream& out);
    void on_stats(std::ostream& out);
    OrderBook& book(const std::string& symbol);

    std::unordered_map<std::string, std::unique_ptr<OrderBook>> books_;
    std::unordered_map<OrderId, std::string> owner_;  // order id -> symbol
    std::uint64_t seq_ = 0;
    std::uint64_t orders_ = 0, trades_ = 0, cancels_ = 0, rejects_ = 0;
    std::uint64_t volume_ = 0;
};

std::string json_escape(const std::string& s);

}  // namespace bourse
