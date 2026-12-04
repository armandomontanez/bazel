// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.devtools.build.lib.analysis.actions;

import com.google.devtools.build.lib.util.StringUtilities;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.starlark.java.eval.EvalException;

/**
 * Single-pass non-cascading template expander that preserves substitution specification order.
 *
 * <p>Substitutions are prioritized in the exact order they were specified: {@code substitutions[0]}
 * claims all left-to-right non-overlapping matches in the original template, {@code
 * substitutions[1]} claims all left-to-right non-overlapping matches within the remaining untouched
 * regions of the template, and so on. Replacement values are never scanned for subsequent keys, and
 * matches never span across a substituted region.
 *
 * <p>Implementation uses an Aho-Corasick automaton to discover candidate matches in a single pass
 * over the template, flushing independent clusters of overlapping candidates as soon as {@code end
 * - depth[state] >= clusterEnd} guarantees no future match can overlap the cluster.
 */
final class NonCascadingTemplateExpander {

  private NonCascadingTemplateExpander() {}

  static String expand(String template, List<Substitution> substitutions)
      throws EvalException, InterruptedException {
    int numSubstitutions = substitutions.size();
    // Evaluate all substitution values once upfront so computed substitutions (e.g. Starlark
    // map_each callbacks) execute deterministically once regardless of match count.
    String[] values = new String[numSubstitutions];
    for (int i = 0; i < numSubstitutions; i++) {
      values[i] = substitutions.get(i).getValue();
    }

    if (numSubstitutions == 0 || template.isEmpty()) {
      return template;
    }
    if (numSubstitutions == 1) {
      return StringUtilities.replaceAllLiteral(
          template, substitutions.get(0).getKey(), values[0]);
    }

    Automaton automaton = new Automaton(substitutions);
    return automaton.expand(template, values);
  }

  private static final class LongBuffer {
    long[] data = new long[32];
    int size = 0;

    void add(long value) {
      if (size == data.length) {
        data = Arrays.copyOf(data, data.length * 2);
      }
      data[size++] = value;
    }
  }

  private static final class Automaton {
    private final int[] rootNext = new int[256];
    private final int singleFirstChar;
    private int[] headEdge;
    private char[] edgeChar;
    private int[] edgeTarget;
    private int[] nextEdge;
    private int[] fail;
    private int[] dictSuffix;
    private int[] terminalRank;
    private int[] depth;
    private final int[] keyLengths;
    private final boolean hasAnyKey;
    private int numStates;
    private int numEdges;

    Automaton(List<Substitution> substitutions) {
      int count = substitutions.size();
      int totalChars = 0;
      int nonEmptyCount = 0;
      int commonFirst = -2; // -2 = unset, -1 = multiple or >= 256
      this.keyLengths = new int[count];

      for (int i = 0; i < count; i++) {
        String key = substitutions.get(i).getKey();
        int len = key.length();
        keyLengths[i] = len;
        if (len > 0) {
          nonEmptyCount++;
          totalChars += len;
          char c0 = key.charAt(0);
          if (c0 >= 256) {
            commonFirst = -1;
          } else if (commonFirst == -2) {
            commonFirst = c0;
          } else if (commonFirst != c0) {
            commonFirst = -1;
          }
        }
      }

      this.hasAnyKey = nonEmptyCount > 0;
      this.singleFirstChar = commonFirst >= 0 ? commonFirst : -1;
      if (!hasAnyKey) {
        return;
      }

      int capStates = totalChars + 1;
      headEdge = new int[capStates];
      Arrays.fill(headEdge, -1);
      terminalRank = new int[capStates];
      Arrays.fill(terminalRank, -1);
      depth = new int[capStates];
      edgeChar = new char[totalChars];
      edgeTarget = new int[totalChars];
      nextEdge = new int[totalChars];
      numStates = 1; // 0 is root
      numEdges = 0;

      for (int i = 0; i < count; i++) {
        String key = substitutions.get(i).getKey();
        if (key.isEmpty()) {
          continue;
        }
        int state = 0;
        for (int p = 0; p < key.length(); p++) {
          char c = key.charAt(p);
          int next = findChild(state, c);
          if (next == -1) {
            next = numStates++;
            depth[next] = p + 1;
            int edge = numEdges++;
            edgeChar[edge] = c;
            edgeTarget[edge] = next;
            nextEdge[edge] = headEdge[state];
            headEdge[state] = edge;
          }
          state = next;
        }
        if (terminalRank[state] == -1) {
          terminalRank[state] = i;
        }
      }

      for (int e = headEdge[0]; e != -1; e = nextEdge[e]) {
        char c = edgeChar[e];
        if (c < 256) {
          rootNext[c] = edgeTarget[e];
        }
      }

      fail = new int[numStates];
      dictSuffix = new int[numStates];
      int[] queue = new int[numStates];
      int qHead = 0;
      int qTail = 0;
      for (int e = headEdge[0]; e != -1; e = nextEdge[e]) {
        queue[qTail++] = edgeTarget[e];
      }
      while (qHead < qTail) {
        int u = queue[qHead++];
        for (int e = headEdge[u]; e != -1; e = nextEdge[e]) {
          char c = edgeChar[e];
          int v = edgeTarget[e];
          int f = fail[u];
          while (f != 0 && findChild(f, c) == -1) {
            f = fail[f];
          }
          int fc = (c < 256 && f == 0) ? rootNext[c] : findChild(f, c);
          if (fc == -1) {
            fc = 0;
          }
          fail[v] = fc;
          dictSuffix[v] = terminalRank[fc] != -1 ? fc : dictSuffix[fc];
          queue[qTail++] = v;
        }
      }
    }

    private int findChild(int state, char c) {
      for (int e = headEdge[state]; e != -1; e = nextEdge[e]) {
        if (edgeChar[e] == c) {
          return edgeTarget[e];
        }
      }
      return -1;
    }

    private int step(int state, char c) {
      while (state != 0) {
        int next = findChild(state, c);
        if (next != -1) {
          return next;
        }
        state = fail[state];
      }
      if (c < 256) {
        return rootNext[c];
      }
      int next = findChild(0, c);
      return next != -1 ? next : 0;
    }

    String expand(String template, String[] values) {
      int n = template.length();
      if (!hasAnyKey || n == 0) {
        return template;
      }

      // Active cluster of potentially overlapping candidates, packed as (rank << 32) | start.
      LongBuffer cluster = new LongBuffer();
      int clusterStart = 0;
      int clusterEnd = 0;
      // Selected non-overlapping matches in ascending start order, packed as (start << 32) | rank.
      LongBuffer winners = new LongBuffer();
      long[] bitset = null;

      int state = 0;
      int pos = 0;
      int singleFirst = this.singleFirstChar;

      while (pos < n) {
        if (state == 0) {
          if (cluster.size > 0) {
            bitset = flushCluster(cluster, clusterStart, clusterEnd, winners, bitset);
          }
          if (singleFirst >= 0) {
            int nextPos = template.indexOf(singleFirst, pos);
            if (nextPos < 0) {
              break;
            }
            pos = nextPos;
            state = rootNext[singleFirst];
          } else {
            char c = template.charAt(pos);
            while (c < 256 && (state = rootNext[c]) == 0) {
              if (++pos == n) {
                break;
              }
              c = template.charAt(pos);
            }
            if (pos == n) {
              break;
            }
            if (c >= 256) {
              state = step(0, c);
            }
          }
        } else {
          state = step(state, template.charAt(pos));
        }

        int end = pos + 1;
        if (cluster.size > 0 && end - depth[state] >= clusterEnd) {
          bitset = flushCluster(cluster, clusterStart, clusterEnd, winners, bitset);
        }

        int matchState = terminalRank[state] != -1 ? state : dictSuffix[state];
        if (matchState != 0) {
          do {
            int rank = terminalRank[matchState];
            int start = end - keyLengths[rank];
            if (cluster.size == 0) {
              clusterStart = start;
              clusterEnd = end;
            } else {
              if (start < clusterStart) {
                clusterStart = start;
              }
              if (end > clusterEnd) {
                clusterEnd = end;
              }
            }
            cluster.add(((long) rank << 32) | Integer.toUnsignedLong(start));
            matchState = dictSuffix[matchState];
          } while (matchState != 0);
        }
        pos++;
      }

      if (cluster.size > 0) {
        flushCluster(cluster, clusterStart, clusterEnd, winners, bitset);
      }
      if (winners.size == 0) {
        return template;
      }

      long totalDelta = 0;
      for (int i = 0; i < winners.size; i++) {
        int rank = (int) winners.data[i];
        totalDelta += (long) values[rank].length() - keyLengths[rank];
      }
      int initialCapacity = (int) Math.clamp(n + totalDelta, 0L, Integer.MAX_VALUE - 8L);
      StringBuilder out = new StringBuilder(initialCapacity);
      int cursor = 0;
      for (int i = 0; i < winners.size; i++) {
        long w = winners.data[i];
        int start = (int) (w >>> 32);
        int rank = (int) w;
        out.append(template, cursor, start);
        out.append(values[rank]);
        cursor = start + keyLengths[rank];
      }
      out.append(template, cursor, n);
      return out.toString();
    }

    private long[] flushCluster(
        LongBuffer cluster, int clusterStart, int clusterEnd, LongBuffer winners, long[] bitset) {
      int count = cluster.size;
      if (count == 1) {
        long packed = cluster.data[0];
        int rank = (int) (packed >>> 32);
        int start = (int) packed;
        winners.add(((long) start << 32) | Integer.toUnsignedLong(rank));
        cluster.size = 0;
        return bitset;
      }

      if (count == 2) {
        long a = cluster.data[0];
        long b = cluster.data[1];
        if (a > b) {
          long tmp = a;
          a = b;
          b = tmp;
        }
        int rankA = (int) (a >>> 32);
        int startA = (int) a;
        int endA = startA + keyLengths[rankA];
        int rankB = (int) (b >>> 32);
        int startB = (int) b;
        int endB = startB + keyLengths[rankB];
        long winA = ((long) startA << 32) | Integer.toUnsignedLong(rankA);
        if (endB <= startA) {
          winners.add(((long) startB << 32) | Integer.toUnsignedLong(rankB));
          winners.add(winA);
        } else if (startB >= endA) {
          winners.add(winA);
          winners.add(((long) startB << 32) | Integer.toUnsignedLong(rankB));
        } else {
          winners.add(winA);
        }
        cluster.size = 0;
        return bitset;
      }

      Arrays.sort(cluster.data, 0, count);
      int width = clusterEnd - clusterStart;
      int winnersBefore = winners.size;

      if (width <= 64) {
        long occupied = 0L;
        for (int i = 0; i < count; i++) {
          long packed = cluster.data[i];
          int rank = (int) (packed >>> 32);
          int start = (int) packed;
          int relStart = start - clusterStart;
          int relEnd = relStart + keyLengths[rank];
          long mask = (-1L << relStart) & (-1L >>> -relEnd);
          if ((occupied & mask) == 0L) {
            occupied |= mask;
            winners.add(((long) start << 32) | Integer.toUnsignedLong(rank));
          }
        }
      } else if (width <= 8192) {
        int words = (width + 63) >>> 6;
        if (bitset == null || bitset.length < words) {
          bitset = new long[Math.max(words, 16)];
        } else {
          Arrays.fill(bitset, 0, words, 0L);
        }
        for (int i = 0; i < count; i++) {
          long packed = cluster.data[i];
          int rank = (int) (packed >>> 32);
          int start = (int) packed;
          int relStart = start - clusterStart;
          int relEnd = relStart + keyLengths[rank];
          if (!overlapsBitset(bitset, relStart, relEnd)) {
            setBitset(bitset, relStart, relEnd);
            winners.add(((long) start << 32) | Integer.toUnsignedLong(rank));
          }
        }
      } else {
        TreeMap<Integer, Integer> accepted = new TreeMap<>();
        for (int i = 0; i < count; i++) {
          long packed = cluster.data[i];
          int rank = (int) (packed >>> 32);
          int start = (int) packed;
          int end = start + keyLengths[rank];
          Map.Entry<Integer, Integer> floor = accepted.floorEntry(start);
          if (floor != null && floor.getValue() > start) {
            continue;
          }
          Map.Entry<Integer, Integer> ceil = accepted.ceilingEntry(start);
          if (ceil != null && ceil.getKey() < end) {
            continue;
          }
          accepted.put(start, end);
          winners.add(((long) start << 32) | Integer.toUnsignedLong(rank));
        }
      }

      if (winners.size - winnersBefore > 1) {
        Arrays.sort(winners.data, winnersBefore, winners.size);
      }
      cluster.size = 0;
      return bitset;
    }

    private static boolean overlapsBitset(long[] bits, int start, int end) {
      int firstWord = start >>> 6;
      int lastWord = (end - 1) >>> 6;
      if (firstWord == lastWord) {
        long mask = (-1L << start) & (-1L >>> -end);
        return (bits[firstWord] & mask) != 0;
      }
      if ((bits[firstWord] & (-1L << start)) != 0) {
        return true;
      }
      for (int w = firstWord + 1; w < lastWord; w++) {
        if (bits[w] != 0) {
          return true;
        }
      }
      return (bits[lastWord] & (-1L >>> -end)) != 0;
    }

    private static void setBitset(long[] bits, int start, int end) {
      int firstWord = start >>> 6;
      int lastWord = (end - 1) >>> 6;
      if (firstWord == lastWord) {
        bits[firstWord] |= (-1L << start) & (-1L >>> -end);
        return;
      }
      bits[firstWord] |= (-1L << start);
      for (int w = firstWord + 1; w < lastWord; w++) {
        bits[w] = -1L;
      }
      bits[lastWord] |= (-1L >>> -end);
    }
  }
}
