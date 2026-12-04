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
import net.starlark.java.eval.EvalException;

/**
 * Unified template expander supporting both cascading ({@code cascadeExpansions = true}) and
 * non-cascading ({@code cascadeExpansions = false}) substitution modes while preserving
 * substitution specification order.
 *
 * <p>Substitutions are prioritized in specification order ({@code substitutions[0]} highest):
 *
 * <ul>
 *   <li>When {@code cascadeExpansions} is {@code false}, matches are selected strictly within
 *       untouched regions of the original template in a single pass; replacement values are never
 *       re-scanned and matches never bridge across substituted spans.
 *   <li>When {@code cascadeExpansions} is {@code true}, substitutions behave identically to
 *       applying {@link StringUtilities#replaceAllLiteral} sequentially in order, but non-cascading
 *       and firewall-isolated interior cascades are batched into a single pass over the template,
 *       only starting a continuation pass from the earliest affected rank when a replacement
 *       interacts with surrounding key characters.
 * </ul>
 */
final class TemplateExpander {

  /**
   * Below or at this active key count, per-key {@link String#indexOf(String, int)} (backed by JVM
   * SIMD intrinsics) is used instead of constructing and stepping the Aho-Corasick trie.
   */
  private static final int SIMD_KEY_THRESHOLD = 8;

  private TemplateExpander() {}

  static String expand(String template, List<Substitution> substitutions, boolean cascadeExpansions)
      throws EvalException, InterruptedException {
    int numSubs = substitutions.size();
    // Evaluate all substitution values once upfront so computed substitutions (e.g. Starlark
    // map_each callbacks) execute deterministically once regardless of match count.
    String[] keys = new String[numSubs];
    String[] values = new String[numSubs];
    for (int i = 0; i < numSubs; i++) {
      Substitution sub = substitutions.get(i);
      keys[i] = sub.getKey();
      values[i] = sub.getValue();
    }

    if (numSubs == 0 || template.isEmpty()) {
      return template;
    }
    if (numSubs == 1) {
      return StringUtilities.replaceAllLiteral(template, keys[0], values[0]);
    }
    if (numSubs == 2 && cascadeExpansions) {
      String first = StringUtilities.replaceAllLiteral(template, keys[0], values[0]);
      return StringUtilities.replaceAllLiteral(first, keys[1], values[1]);
    }

    return new Engine(keys, values, cascadeExpansions).expand(template);
  }

  private static final class Engine {
    private final String[] keys;
    private final String[] values;
    private final boolean cascadeExpansions;
    private final int numSubs;
    private final int[] keyLengths;
    private final int maxKeyLen;
    private final int totalKeyChars;
    private final boolean hasAnyKey;
    private final int singleFirstChar;

    // 256-bit mask of Latin-1 characters appearing in any key, used as a causal firewall in
    // cascading mode: any character outside the key alphabet is permanently immutable and cannot be
    // crossed by any match at any cascade depth.
    private long keyAlpha0;
    private long keyAlpha1;
    private long keyAlpha2;
    private long keyAlpha3;
    private boolean hasHighKeyChar;

    // Aho-Corasick automaton structures (built eagerly when numSubs > SIMD_KEY_THRESHOLD, or lazily
    // if a non-isolated cascading seam check needs multi-pattern matching).
    private boolean trieBuilt;
    private int[] rootNext;
    private int[] singleEdgeChar;
    private int[] singleEdgeTarget;
    private int[] headEdge;
    private char[] edgeChar;
    private int[] edgeTarget;
    private int[] nextEdge;
    private int[] fail;
    private int[] dictSuffix;
    private int[] terminalRank;
    private int[] nextSameKey;
    private boolean hasDuplicateKeys;

    private int[] scanMatchStarts;
    private int[] scanNextMatch;

    Engine(String[] keys, String[] values, boolean cascadeExpansions) {
      this.keys = keys;
      this.values = values;
      this.cascadeExpansions = cascadeExpansions;
      this.numSubs = keys.length;
      this.keyLengths = new int[numSubs];

      int totalChars = 0;
      int maxLen = 0;
      int nonEmptyCount = 0;
      int commonFirst = -2; // -2 = unset, -1 = multiple or >= 256

      for (int i = 0; i < numSubs; i++) {
        String key = keys[i];
        int len = key.length();
        keyLengths[i] = len;
        if (len > 0) {
          nonEmptyCount++;
          totalChars += len;
          if (len > maxLen) {
            maxLen = len;
          }
          char c0 = key.charAt(0);
          if (c0 >= 256) {
            commonFirst = -1;
          } else if (commonFirst == -2) {
            commonFirst = c0;
          } else if (commonFirst != c0) {
            commonFirst = -1;
          }
          if (cascadeExpansions) {
            for (int p = 0; p < len; p++) {
              recordKeyChar(key.charAt(p));
            }
          }
        }
      }

      this.totalKeyChars = totalChars;
      this.maxKeyLen = maxLen;
      this.hasAnyKey = nonEmptyCount > 0;
      this.singleFirstChar = commonFirst >= 0 ? commonFirst : -1;
      if (hasAnyKey && numSubs > SIMD_KEY_THRESHOLD) {
        ensureTrieBuilt();
      }
    }

    private void ensureTrieBuilt() {
      if (trieBuilt) {
        return;
      }
      trieBuilt = true;
      int capStates = totalKeyChars + 1;
      singleEdgeChar = new int[capStates];
      Arrays.fill(singleEdgeChar, -1);
      singleEdgeTarget = new int[capStates];
      headEdge = new int[capStates];
      Arrays.fill(headEdge, -1);
      terminalRank = new int[capStates];
      Arrays.fill(terminalRank, -1);
      edgeChar = new char[totalKeyChars];
      edgeTarget = new int[totalKeyChars];
      nextEdge = new int[totalKeyChars];
      int numStates = 1; // 0 is root
      int numEdges = 0;

      for (int i = 0; i < numSubs; i++) {
        String key = keys[i];
        if (key.isEmpty()) {
          continue;
        }
        int state = 0;
        for (int p = 0; p < key.length(); p++) {
          char c = key.charAt(p);
          int next = findChild(state, c);
          if (next == -1) {
            next = numStates++;
            int prevHead = headEdge[state];
            int edge = numEdges++;
            edgeChar[edge] = c;
            edgeTarget[edge] = next;
            nextEdge[edge] = prevHead;
            headEdge[state] = edge;
            if (prevHead == -1) {
              singleEdgeChar[state] = c;
              singleEdgeTarget[state] = next;
            } else {
              singleEdgeChar[state] = -2;
            }
          }
          state = next;
        }
        if (terminalRank[state] == -1) {
          terminalRank[state] = i;
        } else {
          if (!hasDuplicateKeys) {
            hasDuplicateKeys = true;
            nextSameKey = new int[numSubs];
            Arrays.fill(nextSameKey, -1);
          }
          int curRank = terminalRank[state];
          while (nextSameKey[curRank] != -1) {
            curRank = nextSameKey[curRank];
          }
          nextSameKey[curRank] = i;
        }
      }

      if (singleFirstChar < 0) {
        this.rootNext = new int[256];
        for (int e = headEdge[0]; e != -1; e = nextEdge[e]) {
          char c = edgeChar[e];
          if (c < 256) {
            rootNext[c] = edgeTarget[e];
          }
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
          int fc = (f == 0) ? rootStep(c) : findChild(f, c);
          if (fc == -1) {
            fc = 0;
          }
          fail[v] = fc;
          dictSuffix[v] = terminalRank[fc] != -1 ? fc : dictSuffix[fc];
          queue[qTail++] = v;
        }
      }
    }

    private void recordKeyChar(char c) {
      if (c < 64) {
        keyAlpha0 |= 1L << c;
      } else if (c < 128) {
        keyAlpha1 |= 1L << (c - 64);
      } else if (c < 192) {
        keyAlpha2 |= 1L << (c - 128);
      } else if (c < 256) {
        keyAlpha3 |= 1L << (c - 192);
      } else {
        hasHighKeyChar = true;
      }
    }

    private boolean isInKeyAlphabet(char c) {
      if (c < 64) {
        return (keyAlpha0 & (1L << c)) != 0;
      }
      if (c < 128) {
        return (keyAlpha1 & (1L << (c - 64))) != 0;
      }
      if (c < 192) {
        return (keyAlpha2 & (1L << (c - 128))) != 0;
      }
      if (c < 256) {
        return (keyAlpha3 & (1L << (c - 192))) != 0;
      }
      return hasHighKeyChar;
    }

    private int rootStep(char c) {
      if (singleFirstChar >= 0) {
        return c == singleFirstChar ? 1 : 0;
      }
      if (c < 256) {
        return rootNext[c];
      }
      int next = findChild(0, c);
      return next != -1 ? next : 0;
    }

    private int findChild(int state, char c) {
      int sc = singleEdgeChar[state];
      if (sc >= 0) {
        return sc == c ? singleEdgeTarget[state] : -1;
      }
      if (sc == -1) {
        return -1;
      }
      for (int e = headEdge[state]; e != -1; e = nextEdge[e]) {
        if (edgeChar[e] == c) {
          return edgeTarget[e];
        }
      }
      return -1;
    }

    private int step(int state, char c) {
      int sc = singleEdgeChar[state];
      if (sc == c) {
        return singleEdgeTarget[state];
      }
      if (sc == -2) {
        for (int e = headEdge[state]; e != -1; e = nextEdge[e]) {
          if (edgeChar[e] == c) {
            return edgeTarget[e];
          }
        }
      }
      state = fail[state];
      while (state != 0) {
        int next = findChild(state, c);
        if (next != -1) {
          return next;
        }
        state = fail[state];
      }
      return rootStep(c);
    }

    String expand(String template) {
      if (!hasAnyKey || template.isEmpty()) {
        return template;
      }

      int initCap = Math.clamp(template.length() >>> 4, 32, 4096);
      long[] winners = new long[initCap];
      String[] cascadedValues = cascadeExpansions ? new String[numSubs] : null;
      // Per-rank cache for values[r] interior cascade state:
      // 0 = unchecked, -1 = no interior cascade, -2 = clean pre-cascaded in cascadedValues[r],
      // >0 = 1 + earliest interior cascade rank.
      int[] valueInteriorCascade = cascadeExpansions ? new int[numSubs] : null;

      int[] headByRank = null;
      int[] tailByRank = null;

      String cur = template;
      int minRank = 0;

      while (minRank < numSubs && !cur.isEmpty()) {
        int n = cur.length();
        if (numSubs - minRank == 1) {
          return StringUtilities.replaceAllLiteral(cur, keys[minRank], values[minRank]);
        }

        long[] occupied = new long[(n + 63) >>> 6];
        int winnersSize = 0;
        int contributingRanks = 0;
        int nextPassMinRank = numSubs;
        int rankLimit = numSubs;
        boolean hasAnyPreCascaded = false;
        int[] runEnds = new int[Math.min(numSubs - minRank, 64)];
        int runCount = 0;

        if (numSubs - minRank <= SIMD_KEY_THRESHOLD) {
          for (int r = minRank; r < rankLimit; r++) {
            String k = keys[r];
            int kLen = keyLengths[r];
            if (kLen == 0) {
              continue;
            }
            boolean checkCascade = cascadeExpansions && (r + 1 < rankLimit);
            boolean anyAcceptedForRank = false;
            int pos = 0;
            while ((pos = cur.indexOf(k, pos)) >= 0) {
              int end = pos + kLen;
              int skipTo = firstClearAfterOverlap(occupied, pos, end);
              if (skipTo < 0) {
                int encodedRank = r;
                if (checkCascade) {
                  int cascadeRes =
                      evaluateCascadeAtMatch(
                          cur,
                          n,
                          pos,
                          end,
                          r,
                          winnersSize,
                          occupied,
                          cascadedValues,
                          valueInteriorCascade);
                  if (cascadeRes == -2) {
                    encodedRank = r | 0x8000_0000;
                    hasAnyPreCascaded = true;
                  } else if (cascadeRes < rankLimit) {
                    rankLimit = cascadeRes;
                    nextPassMinRank = cascadeRes;
                    if (r + 1 >= rankLimit) {
                      checkCascade = false;
                    }
                  }
                }
                setBitset(occupied, pos, end);
                if (winnersSize == winners.length) {
                  winners = Arrays.copyOf(winners, winners.length * 2);
                }
                winners[winnersSize++] = ((long) pos << 32) | Integer.toUnsignedLong(encodedRank);
                anyAcceptedForRank = true;
                pos = end;
              } else {
                pos = skipTo;
              }
            }
            if (anyAcceptedForRank) {
              if (runCount < runEnds.length) {
                runEnds[runCount] = winnersSize;
              }
              runCount++;
              contributingRanks++;
            }
          }
          if (winnersSize == 0) {
            return cur;
          }
        } else {
          ensureTrieBuilt();
          if (headByRank == null) {
            headByRank = new int[numSubs];
            tailByRank = new int[numSubs];
          }
          Arrays.fill(headByRank, minRank, numSubs, -1);
          int firstMatchedRank = scanIntoBuckets(cur, n, minRank, headByRank, tailByRank);
          if (firstMatchedRank == numSubs) {
            return cur;
          }
          int[] matchStarts = this.scanMatchStarts;
          int[] nextMatch = this.scanNextMatch;

          for (int r = firstMatchedRank; r < rankLimit; r++) {
            int mIdx = headByRank[r];
            if (mIdx == -1) {
              continue;
            }
            int kLen = keyLengths[r];
            boolean checkCascade = cascadeExpansions && (r + 1 < rankLimit);
            boolean anyAcceptedForRank = false;

            while (mIdx != -1) {
              int start = matchStarts[mIdx];
              int end = start + kLen;
              if (!overlapsBitset(occupied, start, end)) {
                int encodedRank = r;
                if (checkCascade) {
                  int cascadeRes =
                      evaluateCascadeAtMatch(
                          cur,
                          n,
                          start,
                          end,
                          r,
                          winnersSize,
                          occupied,
                          cascadedValues,
                          valueInteriorCascade);
                  if (cascadeRes == -2) {
                    encodedRank = r | 0x8000_0000;
                    hasAnyPreCascaded = true;
                  } else if (cascadeRes < rankLimit) {
                    rankLimit = cascadeRes;
                    nextPassMinRank = cascadeRes;
                    if (r + 1 >= rankLimit) {
                      checkCascade = false;
                    }
                  }
                }
                setBitset(occupied, start, end);
                if (winnersSize == winners.length) {
                  winners = Arrays.copyOf(winners, winners.length * 2);
                }
                winners[winnersSize++] = ((long) start << 32) | Integer.toUnsignedLong(encodedRank);
                anyAcceptedForRank = true;
              }
              mIdx = nextMatch[mIdx];
            }
            if (anyAcceptedForRank) {
              if (runCount < runEnds.length) {
                runEnds[runCount] = winnersSize;
              }
              runCount++;
              contributingRanks++;
            }
          }
        }

        if (contributingRanks > 1) {
          if (runCount <= runEnds.length) {
            sortPreSortedRuns(winners, winnersSize, runEnds, runCount);
          } else {
            Arrays.sort(winners, 0, winnersSize);
          }
        }

        long totalDelta = 0;
        if (!hasAnyPreCascaded) {
          for (int i = 0; i < winnersSize; i++) {
            int rank = (int) winners[i];
            totalDelta += (long) values[rank].length() - keyLengths[rank];
          }
          StringBuilder out =
              new StringBuilder((int) Math.clamp(n + totalDelta, 0L, Integer.MAX_VALUE - 8L));
          int cursor = 0;
          for (int i = 0; i < winnersSize; i++) {
            long w = winners[i];
            int start = (int) (w >>> 32);
            int rank = (int) w;
            out.append(cur, cursor, start);
            out.append(values[rank]);
            cursor = start + keyLengths[rank];
          }
          out.append(cur, cursor, n);
          cur = out.toString();
        } else {
          for (int i = 0; i < winnersSize; i++) {
            int encodedRank = (int) winners[i];
            int rank = encodedRank & 0x7FFF_FFFF;
            String v = encodedRank < 0 ? cascadedValues[rank] : values[rank];
            totalDelta += (long) v.length() - keyLengths[rank];
          }
          StringBuilder out =
              new StringBuilder((int) Math.clamp(n + totalDelta, 0L, Integer.MAX_VALUE - 8L));
          int cursor = 0;
          for (int i = 0; i < winnersSize; i++) {
            long w = winners[i];
            int start = (int) (w >>> 32);
            int encodedRank = (int) w;
            int rank = encodedRank & 0x7FFF_FFFF;
            String v = encodedRank < 0 ? cascadedValues[rank] : values[rank];
            out.append(cur, cursor, start);
            out.append(v);
            cursor = start + keyLengths[rank];
          }
          out.append(cur, cursor, n);
          cur = out.toString();
        }

        if (!cascadeExpansions) {
          return cur;
        }
        minRank = nextPassMinRank;
      }

      return cur;
    }

    private int scanIntoBuckets(
        String cur, int n, int minRank, int[] headByRank, int[] tailByRank) {
      int initCap = Math.clamp(n >>> 4, 32, 4096);
      if (scanMatchStarts == null) {
        scanMatchStarts = new int[initCap];
        scanNextMatch = new int[initCap];
      }
      int[] matchStarts = scanMatchStarts;
      int[] nextMatch = scanNextMatch;
      int matchCount = 0;
      int firstMatchedRank = numSubs;

      int state = 0;
      int pos = 0;
      int singleFirst = this.singleFirstChar;
      int[] rNext = this.rootNext;
      int[] sChar = this.singleEdgeChar;
      int[] sTarget = this.singleEdgeTarget;
      int[] tRank = this.terminalRank;
      int[] dSuffix = this.dictSuffix;
      boolean dupKeys = this.hasDuplicateKeys;

      while (pos < n) {
        if (state == 0) {
          if (singleFirst >= 0) {
            int nextPos = cur.indexOf(singleFirst, pos);
            if (nextPos < 0) {
              break;
            }
            pos = nextPos;
            state = 1;
          } else {
            char c = cur.charAt(pos);
            while (c < 256 && (state = rNext[c]) == 0) {
              if (++pos == n) {
                break;
              }
              c = cur.charAt(pos);
            }
            if (pos == n) {
              break;
            }
            if (c >= 256) {
              state = rootStep(c);
            }
          }
        } else {
          char c = cur.charAt(pos);
          state = sChar[state] == c ? sTarget[state] : step(state, c);
        }

        int mState = tRank[state] != -1 ? state : dSuffix[state];
        if (mState != 0) {
          int end = pos + 1;
          if (!dupKeys) {
            do {
              int rank = tRank[mState];
              if (rank >= minRank) {
                if (rank < firstMatchedRank) {
                  firstMatchedRank = rank;
                }
                if (matchCount == matchStarts.length) {
                  int newCap = matchStarts.length * 2;
                  matchStarts = Arrays.copyOf(matchStarts, newCap);
                  nextMatch = Arrays.copyOf(nextMatch, newCap);
                }
                int idx = matchCount++;
                matchStarts[idx] = end - keyLengths[rank];
                nextMatch[idx] = -1;
                if (headByRank[rank] == -1) {
                  headByRank[rank] = idx;
                } else {
                  nextMatch[tailByRank[rank]] = idx;
                }
                tailByRank[rank] = idx;
              }
              mState = dSuffix[mState];
            } while (mState != 0);
          } else {
            do {
              for (int rank = tRank[mState]; rank != -1; rank = nextSameKey[rank]) {
                if (rank >= minRank) {
                  if (rank < firstMatchedRank) {
                    firstMatchedRank = rank;
                  }
                  if (matchCount == matchStarts.length) {
                    int newCap = matchStarts.length * 2;
                    matchStarts = Arrays.copyOf(matchStarts, newCap);
                    nextMatch = Arrays.copyOf(nextMatch, newCap);
                  }
                  int idx = matchCount++;
                  matchStarts[idx] = end - keyLengths[rank];
                  nextMatch[idx] = -1;
                  if (headByRank[rank] == -1) {
                    headByRank[rank] = idx;
                  } else {
                    nextMatch[tailByRank[rank]] = idx;
                  }
                  tailByRank[rank] = idx;
                }
              }
              mState = dSuffix[mState];
            } while (mState != 0);
          }
        }
        pos++;
      }
      this.scanMatchStarts = matchStarts;
      this.scanNextMatch = nextMatch;
      return matchCount == 0 ? numSubs : firstMatchedRank;
    }

    private static void sortPreSortedRuns(long[] a, int totalSize, int[] runEnds, int runCount) {
      if (totalSize < 64) {
        Arrays.sort(a, 0, totalSize);
        return;
      }
      long[] aux = new long[totalSize];
      long[] src = a;
      long[] dst = aux;
      int activeRuns = runCount;
      while (activeRuns > 1) {
        int nextRuns = 0;
        int runStart = 0;
        for (int r = 0; r < activeRuns; r += 2) {
          if (r + 1 < activeRuns) {
            int mid = runEnds[r];
            int end = runEnds[r + 1];
            mergeRuns(src, dst, runStart, mid, end);
            runEnds[nextRuns++] = end;
            runStart = end;
          } else {
            int end = runEnds[r];
            System.arraycopy(src, runStart, dst, runStart, end - runStart);
            runEnds[nextRuns++] = end;
          }
        }
        long[] tmp = src;
        src = dst;
        dst = tmp;
        activeRuns = nextRuns;
      }
      if (src != a) {
        System.arraycopy(src, 0, a, 0, totalSize);
      }
    }

    private static void mergeRuns(long[] src, long[] dst, int start, int mid, int end) {
      int i = start;
      int j = mid;
      int k = start;
      while (i < mid && j < end) {
        if (src[i] <= src[j]) {
          dst[k++] = src[i++];
        } else {
          dst[k++] = src[j++];
        }
      }
      if (i < mid) {
        System.arraycopy(src, i, dst, k, mid - i);
      } else if (j < end) {
        System.arraycopy(src, j, dst, k, end - j);
      }
    }

    /**
     * Evaluates cascade impact of replacing {@code cur[start..end)} at rank {@code r}: returns
     * {@code numSubs} if no cascade, {@code -2} if isolated pre-cascaded value in {@code
     * cascadedValues[r]} can be spliced directly, or the earliest rank {@code > r} that requires a
     * continuation pass.
     */
    private int evaluateCascadeAtMatch(
        String cur,
        int n,
        int start,
        int end,
        int r,
        int winnersSize,
        long[] occupied,
        String[] cascadedValues,
        int[] valueInteriorCascade) {
      int leftLimit = Math.max(0, start - maxKeyLen + 1);
      int leftStart = start;
      while (leftStart > leftLimit && isInKeyAlphabet(cur.charAt(leftStart - 1))) {
        leftStart--;
      }
      int rightLimit = Math.min(n, end + maxKeyLen - 1);
      int rightEnd = end;
      while (rightEnd < rightLimit && isInKeyAlphabet(cur.charAt(rightEnd))) {
        rightEnd++;
      }

      if (leftStart == start && rightEnd == end) {
        int cached = valueInteriorCascade[r];
        if (cached == 0) {
          int interiorMin = scanInteriorMinRank(values[r], r);
          if (interiorMin == numSubs) {
            cached = -1;
          } else {
            String pre = cascadeSuffix(values[r], r + 1);
            if (scanInteriorMinRank(pre, r) == numSubs) {
              cascadedValues[r] = pre;
              cached = -2;
            } else {
              cached = interiorMin + 1;
            }
          }
          valueInteriorCascade[r] = cached;
        }
        if (cached == -2) {
          return -2;
        }
        return cached > 0 ? (cached - 1) : numSubs;
      }

      if (winnersSize > 0 && overlapsBitset(occupied, leftStart, rightEnd)) {
        return r + 1;
      }
      return findSeamCascadeRank(
          cur, leftStart, start, end, rightEnd, r, values[r], valueInteriorCascade);
    }

    private String cascadeSuffix(String s, int fromRank) {
      for (int j = fromRank; j < numSubs; j++) {
        s = StringUtilities.replaceAllLiteral(s, keys[j], values[j]);
      }
      return s;
    }

    private int findSeamCascadeRank(
        String cur,
        int leftStart,
        int start,
        int end,
        int rightEnd,
        int r,
        String val,
        int[] valueInteriorCascade) {
      ensureTrieBuilt();
      int minFound = numSubs;
      int vLen = val.length();
      int ctxRadius = maxKeyLen - 1;
      int leftLen = start - leftStart;

      if (vLen <= 2 * ctxRadius) {
        int state = 0;
        for (int i = leftStart; i < start; i++) {
          state = step(state, cur.charAt(i));
        }
        for (int i = 0; i < vLen; i++) {
          state = step(state, val.charAt(i));
          minFound =
              checkCascadeMatches(state, leftLen + i + 1, leftLen, leftLen + vLen, r, minFound);
        }
        for (int i = end; i < rightEnd; i++) {
          state = step(state, cur.charAt(i));
          minFound =
              checkCascadeMatches(
                  state, leftLen + vLen + (i - end) + 1, leftLen, leftLen + vLen, r, minFound);
        }
        return minFound;
      }

      int cached = valueInteriorCascade[r];
      if (cached == 0 || cached == -2) {
        int interiorMin = scanInteriorMinRank(val, r);
        if (cached == 0) {
          valueInteriorCascade[r] = interiorMin == numSubs ? -1 : (interiorMin + 1);
        }
        if (interiorMin < numSubs) {
          minFound = interiorMin;
        }
      } else if (cached > 0) {
        minFound = cached - 1;
      }

      if (leftStart < start) {
        int state = 0;
        for (int i = leftStart; i < start; i++) {
          state = step(state, cur.charAt(i));
        }
        for (int i = 0; i < ctxRadius; i++) {
          state = step(state, val.charAt(i));
          minFound =
              checkCascadeMatches(state, leftLen + i + 1, leftLen, leftLen + vLen, r, minFound);
        }
      }

      if (end < rightEnd) {
        int state = 0;
        int rightValStart = vLen - ctxRadius;
        for (int i = rightValStart; i < vLen; i++) {
          state = step(state, val.charAt(i));
        }
        for (int i = end; i < rightEnd; i++) {
          state = step(state, cur.charAt(i));
          int virtualEnd = ctxRadius + (i - end) + 1;
          minFound = checkCascadeMatches(state, virtualEnd, 0, ctxRadius, r, minFound);
        }
      }
      return minFound;
    }

    private int scanInteriorMinRank(String val, int r) {
      if (val.isEmpty()) {
        return numSubs;
      }
      if (singleFirstChar >= 0 && val.indexOf(singleFirstChar) < 0) {
        return numSubs;
      }
      if (!trieBuilt && numSubs - (r + 1) <= SIMD_KEY_THRESHOLD) {
        for (int j = r + 1; j < numSubs; j++) {
          String k = keys[j];
          if (!k.isEmpty() && val.indexOf(k) >= 0) {
            return j;
          }
        }
        return numSubs;
      }
      ensureTrieBuilt();
      int vLen = val.length();
      int interiorMin = numSubs;
      int state = 0;
      int pos = 0;
      while (pos < vLen) {
        if (state == 0 && singleFirstChar >= 0) {
          int nextPos = val.indexOf(singleFirstChar, pos);
          if (nextPos < 0) {
            break;
          }
          pos = nextPos;
          state = 1;
        } else if (state == 0) {
          char c = val.charAt(pos);
          while (c < 256 && (state = rootNext[c]) == 0) {
            if (++pos == vLen) {
              break;
            }
            c = val.charAt(pos);
          }
          if (pos == vLen) {
            break;
          }
          if (c >= 256) {
            state = rootStep(c);
          }
        } else {
          state = step(state, val.charAt(pos));
        }
        int mState = terminalRank[state] != -1 ? state : dictSuffix[state];
        while (mState != 0) {
          for (int mr = terminalRank[mState];
              mr != -1;
              mr = hasDuplicateKeys ? nextSameKey[mr] : -1) {
            if (mr > r && mr < interiorMin) {
              interiorMin = mr;
            }
          }
          mState = dictSuffix[mState];
        }
        pos++;
      }
      return interiorMin;
    }

    private int checkCascadeMatches(
        int state, int virtualEnd, int valStart, int valEnd, int r, int minFound) {
      int mState = terminalRank[state] != -1 ? state : dictSuffix[state];
      while (mState != 0) {
        for (int mr = terminalRank[mState];
            mr != -1;
            mr = hasDuplicateKeys ? nextSameKey[mr] : -1) {
          if (mr > r && mr < minFound) {
            int mStart = virtualEnd - keyLengths[mr];
            boolean touchesVal =
                valStart < valEnd
                    ? (mStart < valEnd && virtualEnd > valStart)
                    : (mStart < valStart && virtualEnd > valStart);
            if (touchesVal) {
              minFound = mr;
            }
          }
        }
        mState = dictSuffix[mState];
      }
      return minFound;
    }

    static int firstClearAfterOverlap(long[] bits, int start, int end) {
      int firstWord = start >>> 6;
      int lastWord = (end - 1) >>> 6;
      int setWord = -1;
      long masked = 0L;
      if (firstWord == lastWord) {
        long mask = (-1L << start) & (-1L >>> -end);
        masked = bits[firstWord] & mask;
        if (masked == 0L) {
          return -1;
        }
        setWord = firstWord;
      } else {
        masked = bits[firstWord] & (-1L << start);
        if (masked != 0L) {
          setWord = firstWord;
        } else {
          for (int w = firstWord + 1; w < lastWord; w++) {
            if (bits[w] != 0L) {
              setWord = w;
              masked = bits[w];
              break;
            }
          }
          if (setWord == -1) {
            masked = bits[lastWord] & (-1L >>> -end);
            if (masked == 0L) {
              return -1;
            }
            setWord = lastWord;
          }
        }
      }
      int firstSetBitInWord = Long.numberOfTrailingZeros(masked);
      long inv = ~(bits[setWord] | ((1L << firstSetBitInWord) - 1L));
      if (inv != 0L) {
        return (setWord << 6) + Long.numberOfTrailingZeros(inv);
      }
      for (int w = setWord + 1; w < bits.length; w++) {
        long invW = ~bits[w];
        if (invW != 0L) {
          return (w << 6) + Long.numberOfTrailingZeros(invW);
        }
      }
      return bits.length << 6;
    }

    static boolean overlapsBitset(long[] bits, int start, int end) {
      if (start >= end) {
        return false;
      }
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

    static void setBitset(long[] bits, int start, int end) {
      if (start >= end) {
        return;
      }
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
