CXX ?= g++
CXXFLAGS ?= -std=c++17 -O2 -Wall -Wextra -Wpedantic
SRC = src/order_book.cpp src/engine.cpp
BIN = build

all: $(BIN)/bourse-engine

$(BIN):
	mkdir -p $(BIN)

$(BIN)/bourse-engine: $(SRC) src/main.cpp src/*.hpp | $(BIN)
	$(CXX) $(CXXFLAGS) -static-libstdc++ -static-libgcc -o $@ $(SRC) src/main.cpp

$(BIN)/test_engine: $(SRC) tests/test_engine.cpp src/*.hpp | $(BIN)
	$(CXX) $(CXXFLAGS) -fsanitize=address,undefined -g -o $@ $(SRC) tests/test_engine.cpp

$(BIN)/bench: $(SRC) bench/bench.cpp src/*.hpp | $(BIN)
	$(CXX) $(CXXFLAGS) -O3 -o $@ $(SRC) bench/bench.cpp

test: $(BIN)/test_engine
	./$(BIN)/test_engine

bench: $(BIN)/bench
	./$(BIN)/bench

clean:
	rm -rf $(BIN)

.PHONY: all test bench clean
