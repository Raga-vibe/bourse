#include "order_book.hpp"

#include <algorithm>

namespace bourse {

const char* to_string(Status s) {
    switch (s) {
        case Status::Resting: return "resting";
        case Status::Filled: return "filled";
        case Status::Partial: return "partial";
        case Status::Cancelled: return "cancelled";
        case Status::Rejected: return "rejected";
    }
    return "unknown";
}

namespace {
// Does the incoming order accept a resting price?
bool crosses(const Order& in, Price resting) {
    if (in.type == OrderType::Market) return true;
    return in.side == Side::Buy ? resting <= in.price : resting >= in.price;
}
}  // namespace

template <typename Book>
Qty OrderBook::available(const Order& in, const Book& book) const {
    Qty total = 0;
    for (const auto& [price, queue] : book) {
        if (!crosses(in, price)) break;
        for (const auto& o : queue) {
            if (o.trader == in.trader) return total;  // matching stops at STP
            total += o.qty;
            if (total >= in.qty) return total;
        }
    }
    return total;
}

template <typename Book>
void OrderBook::match(Order& in, Book& book, Result& r) {
    auto level = book.begin();
    while (in.qty > 0 && level != book.end() && crosses(in, level->first)) {
        Queue& q = level->second;
        for (auto it = q.begin(); it != q.end() && in.qty > 0;) {
            // Self-trade prevention: cancel the incoming remainder rather
            // than let a trader print against themselves.
            if (it->trader == in.trader) {
                r.reason = "self-trade prevented";
                in.qty = 0;
                in.type = OrderType::Ioc;  // never rest after an STP stop
                return;
            }
            Qty q_fill = std::min(in.qty, it->qty);
            Trade t;
            t.price = level->first;   // trade at the resting order's price
            t.qty = q_fill;
            t.aggressor = in.side;
            if (in.side == Side::Buy) {
                t.buy_id = in.id; t.buyer = in.trader;
                t.sell_id = it->id; t.seller = it->trader;
            } else {
                t.sell_id = in.id; t.seller = in.trader;
                t.buy_id = it->id; t.buyer = it->trader;
            }
            r.trades.push_back(std::move(t));
            in.qty -= q_fill;
            it->qty -= q_fill;
            r.filled += q_fill;
            if (it->qty == 0) {
                index_.erase(it->id);
                it = q.erase(it);
            } else {
                ++it;
            }
        }
        if (q.empty()) level = book.erase(level);
        else ++level;
    }
}

void OrderBook::rest(const Order& o) {
    if (o.side == Side::Buy) {
        auto& q = bids_[o.price];
        auto it = q.insert(q.end(), o);
        index_[o.id] = Locator{o.side, o.price, it};
    } else {
        auto& q = asks_[o.price];
        auto it = q.insert(q.end(), o);
        index_[o.id] = Locator{o.side, o.price, it};
    }
}

Result OrderBook::submit(Order in) {
    Result r;
    const Qty original = in.qty;
    if (in.qty <= 0) { r.reason = "quantity must be positive"; return r; }
    if (in.type != OrderType::Market && in.price <= 0) {
        r.reason = "price must be positive"; r.remaining = in.qty; return r;
    }
    if (index_.count(in.id)) { r.reason = "duplicate order id"; r.remaining = in.qty; return r; }

    if (in.type == OrderType::Fok) {
        Qty avail = in.side == Side::Buy ? available(in, asks_) : available(in, bids_);
        if (avail < in.qty) {
            r.status = Status::Cancelled;
            r.reason = "fill-or-kill: insufficient liquidity";
            r.remaining = 0;
            return r;
        }
    }

    if (in.side == Side::Buy) match(in, asks_, r);
    else match(in, bids_, r);

    if (in.qty == 0) {
        if (r.filled == original) {
            r.status = Status::Filled;
        } else {
            r.status = r.filled > 0 ? Status::Partial : Status::Cancelled;
        }
        r.remaining = 0;
        return r;
    }

    if (in.type == OrderType::Limit) {
        rest(in);
        r.status = r.filled > 0 ? Status::Partial : Status::Resting;
        r.remaining = in.qty;
    } else {
        // Market / IOC remainder is cancelled, never rested.
        r.status = r.filled > 0 ? Status::Partial : Status::Cancelled;
        if (r.reason.empty())
            r.reason = in.type == OrderType::Market ? "market: no more liquidity"
                                                    : "ioc: remainder cancelled";
        r.remaining = 0;
    }
    return r;
}

bool OrderBook::cancel(OrderId id, Order* out) {
    auto f = index_.find(id);
    if (f == index_.end()) return false;
    Locator loc = f->second;
    if (out) *out = *loc.it;
    if (loc.side == Side::Buy) {
        auto lvl = bids_.find(loc.price);
        lvl->second.erase(loc.it);
        if (lvl->second.empty()) bids_.erase(lvl);
    } else {
        auto lvl = asks_.find(loc.price);
        lvl->second.erase(loc.it);
        if (lvl->second.empty()) asks_.erase(lvl);
    }
    index_.erase(f);
    return true;
}

template <typename Book>
std::vector<Level> OrderBook::levels(const Book& book, std::size_t depth) {
    std::vector<Level> out;
    for (const auto& [price, q] : book) {
        if (out.size() >= depth) break;
        Qty total = 0;
        for (const auto& o : q) total += o.qty;
        out.push_back(Level{price, total, static_cast<int>(q.size())});
    }
    return out;
}

std::vector<Level> OrderBook::bids(std::size_t depth) const { return levels(bids_, depth); }
std::vector<Level> OrderBook::asks(std::size_t depth) const { return levels(asks_, depth); }

bool OrderBook::best_bid(Price& p) const {
    if (bids_.empty()) return false;
    p = bids_.begin()->first;
    return true;
}
bool OrderBook::best_ask(Price& p) const {
    if (asks_.empty()) return false;
    p = asks_.begin()->first;
    return true;
}

}  // namespace bourse
