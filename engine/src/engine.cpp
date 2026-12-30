#include "engine.hpp"

#include <chrono>
#include <sstream>

namespace bourse {

std::string json_escape(const std::string& s) {
    std::string o;
    o.reserve(s.size() + 2);
    for (char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) o += '?';
                else o += c;
        }
    }
    return o;
}

namespace {
bool valid_symbol(const std::string& s) {
    if (s.empty() || s.size() > 12) return false;
    for (char c : s)
        if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return false;
    return true;
}

void reject(std::ostream& out, unsigned long long id, const std::string& why) {
    out << "{\"t\":\"ack\",\"id\":" << id << ",\"status\":\"rejected\",\"filled\":0,"
        << "\"remaining\":0,\"reason\":\"" << json_escape(why) << "\"}\n";
}
}  // namespace

OrderBook& Engine::book(const std::string& symbol) {
    auto& slot = books_[symbol];
    if (!slot) slot = std::make_unique<OrderBook>(symbol);
    return *slot;
}

void Engine::on_new(std::istringstream& in, std::ostream& out) {
    unsigned long long id = 0;
    std::string sym, side, type, trader;
    long long price = 0, qty = 0;
    if (!(in >> id >> sym >> side >> type >> price >> qty >> trader)) {
        ++rejects_;
        reject(out, id, "malformed new-order command");
        return;
    }
    if (!valid_symbol(sym)) { ++rejects_; reject(out, id, "bad symbol"); return; }
    if (side != "B" && side != "S") { ++rejects_; reject(out, id, "bad side"); return; }
    if (type != "L" && type != "M" && type != "I" && type != "F") {
        ++rejects_; reject(out, id, "bad order type"); return;
    }
    if (owner_.count(id)) { ++rejects_; reject(out, id, "duplicate order id"); return; }

    Order o{id, trader, static_cast<Side>(side[0]), static_cast<OrderType>(type[0]),
            price, qty, ++seq_};
    ++orders_;
    Result r = book(sym).submit(o);
    if (r.status == Status::Rejected) ++rejects_;

    for (const Trade& t : r.trades) {
        ++trades_;
        volume_ += static_cast<std::uint64_t>(t.qty);
        out << "{\"t\":\"trade\",\"sym\":\"" << sym << "\",\"px\":" << t.price
            << ",\"qty\":" << t.qty << ",\"buy\":" << t.buy_id << ",\"sell\":" << t.sell_id
            << ",\"buyer\":\"" << json_escape(t.buyer) << "\",\"seller\":\""
            << json_escape(t.seller) << "\",\"aggr\":\"" << static_cast<char>(t.aggressor)
            << "\"}\n";
        // A fully filled resting order leaves the index.
        OrderBook& b = book(sym);
        OrderId passive = t.aggressor == Side::Buy ? t.sell_id : t.buy_id;
        if (!b.contains(passive)) owner_.erase(passive);
    }
    if (r.status == Status::Resting || (r.status == Status::Partial && r.remaining > 0))
        owner_[id] = sym;

    out << "{\"t\":\"ack\",\"id\":" << id << ",\"status\":\"" << to_string(r.status)
        << "\",\"filled\":" << r.filled << ",\"remaining\":" << r.remaining;
    if (!r.reason.empty()) out << ",\"reason\":\"" << json_escape(r.reason) << "\"";
    out << "}\n";
}

void Engine::on_cancel(std::istringstream& in, std::ostream& out) {
    unsigned long long id = 0;
    if (!(in >> id)) { reject(out, 0, "malformed cancel"); return; }
    auto f = owner_.find(id);
    Order gone{};
    if (f == owner_.end() || !book(f->second).cancel(id, &gone)) {
        out << "{\"t\":\"cancel\",\"id\":" << id << ",\"ok\":false,\"reason\":\"unknown or already done\"}\n";
        return;
    }
    owner_.erase(f);
    ++cancels_;
    out << "{\"t\":\"cancel\",\"id\":" << id << ",\"ok\":true,\"remaining\":" << gone.qty << "}\n";
}

void Engine::on_depth(std::istringstream& in, std::ostream& out) {
    std::string sym;
    std::size_t depth = 10;
    in >> sym >> depth;
    if (depth == 0 || depth > 100) depth = 10;
    OrderBook& b = book(sym);
    auto write = [&](const char* name, const std::vector<Level>& lv) {
        out << "\"" << name << "\":[";
        for (std::size_t i = 0; i < lv.size(); ++i) {
            if (i) out << ",";
            out << "[" << lv[i].price << "," << lv[i].qty << "," << lv[i].orders << "]";
        }
        out << "]";
    };
    out << "{\"t\":\"depth\",\"sym\":\"" << json_escape(sym) << "\",";
    write("bids", b.bids(depth));
    out << ",";
    write("asks", b.asks(depth));
    out << "}\n";
}

void Engine::on_stats(std::ostream& out) {
    std::size_t resting = 0;
    for (const auto& [_, b] : books_) resting += b->resting_orders();
    out << "{\"t\":\"stats\",\"orders\":" << orders_ << ",\"trades\":" << trades_
        << ",\"cancels\":" << cancels_ << ",\"rejects\":" << rejects_
        << ",\"volume\":" << volume_ << ",\"resting\":" << resting
        << ",\"books\":" << books_.size() << "}\n";
}

bool Engine::handle(const std::string& line, std::ostream& out) {
    static std::uint64_t cmd_seq = 0;
    auto start = std::chrono::steady_clock::now();
    std::istringstream in(line);
    std::string op;
    in >> op;
    bool keep = true;
    if (op == "N") on_new(in, out);
    else if (op == "C") on_cancel(in, out);
    else if (op == "D") on_depth(in, out);
    else if (op == "T") on_stats(out);
    else if (op == "Q") keep = false;
    else if (!op.empty()) out << "{\"t\":\"error\",\"reason\":\"unknown command\"}\n";
    auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                  std::chrono::steady_clock::now() - start).count();
    out << "{\"t\":\"done\",\"seq\":" << ++cmd_seq << ",\"ns\":" << ns << "}\n";
    out.flush();
    return keep;
}

}  // namespace bourse
