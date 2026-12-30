// Bourse matching engine: one limit order book per symbol.
// Price-time priority, integer prices (ticks), O(log P) insert, O(1) cancel.
#pragma once

#include <cstdint>
#include <functional>
#include <list>
#include <map>
#include <string>
#include <unordered_map>
#include <vector>

namespace bourse {

enum class Side : char { Buy = 'B', Sell = 'S' };

// LIMIT rests the remainder, MARKET never rests, IOC fills what it can now,
// FOK fills completely now or not at all.
enum class OrderType : char { Limit = 'L', Market = 'M', Ioc = 'I', Fok = 'F' };

using OrderId = std::uint64_t;
using Price = std::int64_t;     // ticks (1 tick = 0.01)
using Qty = std::int64_t;

struct Order {
    OrderId id;
    std::string trader;
    Side side;
    OrderType type;
    Price price;   // ignored for Market
    Qty qty;       // remaining quantity
    std::uint64_t seq;  // arrival sequence, the time half of price-time priority
};

struct Trade {
    OrderId buy_id;
    OrderId sell_id;
    std::string buyer;
    std::string seller;
    Price price;
    Qty qty;
    Side aggressor;
};

enum class Status { Resting, Filled, Partial, Cancelled, Rejected };

struct Result {
    Status status = Status::Rejected;
    Qty filled = 0;
    Qty remaining = 0;
    std::string reason;     // set when Rejected or Cancelled
    std::vector<Trade> trades;
};

struct Level {
    Price price;
    Qty qty;
    int orders;
};

class OrderBook {
public:
    explicit OrderBook(std::string symbol) : symbol_(std::move(symbol)) {}

    Result submit(Order order);
    bool cancel(OrderId id, Order* out = nullptr);

    std::vector<Level> bids(std::size_t depth) const;
    std::vector<Level> asks(std::size_t depth) const;
    bool best_bid(Price& p) const;
    bool best_ask(Price& p) const;
    std::size_t resting_orders() const { return index_.size(); }
    const std::string& symbol() const { return symbol_; }
    bool contains(OrderId id) const { return index_.count(id) != 0; }

private:
    using Queue = std::list<Order>;
    using BidMap = std::map<Price, Queue, std::greater<Price>>;
    using AskMap = std::map<Price, Queue, std::less<Price>>;

    struct Locator {
        Side side;
        Price price;
        Queue::iterator it;
    };

    template <typename Book>
    void match(Order& in, Book& book, Result& r);
    template <typename Book>
    Qty available(const Order& in, const Book& book) const;
    template <typename Book>
    static std::vector<Level> levels(const Book& book, std::size_t depth);
    void rest(const Order& o);

    std::string symbol_;
    BidMap bids_;
    AskMap asks_;
    std::unordered_map<OrderId, Locator> index_;
};

const char* to_string(Status s);

}  // namespace bourse
