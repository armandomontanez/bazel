// Copyright 2015 The Bazel Authors. All rights reserved.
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

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.actions.util.ActionsTestUtil.NULL_ACTION_OWNER;

import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionExecutionContext;
import com.google.devtools.build.lib.actions.ActionExecutionContext.LostInputsCheck;
import com.google.devtools.build.lib.actions.ActionInputPrefetcher;
import com.google.devtools.build.lib.actions.ActionKeyContext;
import com.google.devtools.build.lib.actions.ActionResult;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.DiscoveredModulesPruner;
import com.google.devtools.build.lib.actions.Executor;
import com.google.devtools.build.lib.actions.ThreadStateReceiver;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.exec.util.TestExecutorBuilder;
import com.google.devtools.build.lib.testutil.FoundationTestCase;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.util.StringEncoding;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import net.starlark.java.eval.EvalException;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests {@link TemplateExpansionAction}.
 */
@RunWith(JUnit4.class)
public class TemplateExpansionActionTest extends FoundationTestCase {

  private static final String TEMPLATE = Joiner.on('\n').join("key=%key%", "value=%value%");
  private static final String SPECIAL_CHARS = "Š©±½_strøget";

  private ArtifactRoot outputRoot;
  private Artifact inputArtifact;
  private Artifact outputArtifact;
  private Path output;
  private List<Substitution> substitutions;
  private BlazeDirectories directories;
  private final ActionKeyContext actionKeyContext = new ActionKeyContext();

  @Before
  public final void createDirectoriesAndTools() throws Exception {
    createArtifacts(TEMPLATE);

    substitutions = new ArrayList<>();
    substitutions.add(Substitution.of("%key%", "foo"));
    substitutions.add(Substitution.of("%value%", "bar"));
    directories =
        new BlazeDirectories(
            new ServerDirectories(
                scratch.resolve("/install"),
                scratch.resolve("/base"),
                scratch.resolve("/userRoot")),
            scratch.resolve("/workspace"),
            "mock-product-name");
  }

  private void createArtifacts(String template) throws Exception {
    ArtifactRoot workspace = ArtifactRoot.asSourceRoot(Root.fromPath(scratch.dir("/workspace")));
    scratch.dir("/workspace/out");
    outputRoot = ArtifactRoot.asDerivedRoot(scratch.dir("/workspace"), RootType.OUTPUT, "out");
    Path input = scratch.overwriteFile("/workspace/input.txt", StandardCharsets.UTF_8, template);
    inputArtifact = ActionsTestUtil.createArtifact(workspace, input);
    output = scratch.resolve("/workspace/out/destination.txt");
    outputArtifact = ActionsTestUtil.createArtifact(outputRoot, output);
  }

  private TemplateExpansionAction create() {
    TemplateExpansionAction result = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact, Template.forString(TEMPLATE), substitutions, false);
    return result;
  }

  @Test
  public void testInputsIsEmpty() {
    assertThat(create().getInputs().toList()).isEmpty();
  }

  @Test
  public void testDestinationArtifactIsOutput() {
    assertThat(create().getOutputs()).containsExactly(outputArtifact);
  }

  @Test
  public void testExpansion() throws Exception {
    Executor executor = new TestExecutorBuilder(fileSystem, directories).build();
    ActionResult unused = create().execute(createContext(executor));
    String content = FileSystemUtils.readContentAsLatin1(output);
    String expected = Joiner.on('\n').join("key=foo", "value=bar");
    assertThat(content).isEqualTo(expected);
  }

  @Test
  public void testKeySameIfSame() throws Exception {
    Artifact outputArtifact2 =
        ActionsTestUtil.createArtifact(
            outputRoot, scratch.resolve("/workspace/out/destination.txt"));
    TemplateExpansionAction a = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);
    TemplateExpansionAction b = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact2, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);

    assertThat(computeKey(a)).isEqualTo(computeKey(b));
  }

  @Test
  public void testKeyDiffersForSubstitution() throws Exception {
    Artifact outputArtifact2 =
        ActionsTestUtil.createArtifact(
            outputRoot, scratch.resolve("/workspace/out/destination.txt"));
    TemplateExpansionAction a = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);
    TemplateExpansionAction b = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact2, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo2")), false);

    assertThat(computeKey(a)).isNotEqualTo(computeKey(b));
  }

  @Test
  public void testKeyDiffersForExecutable() throws Exception {
    Artifact outputArtifact2 =
        ActionsTestUtil.createArtifact(
            outputRoot, scratch.resolve("/workspace/out/destination.txt"));
    TemplateExpansionAction a = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);
    TemplateExpansionAction b = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact2, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), true);

    assertThat(computeKey(a)).isNotEqualTo(computeKey(b));
  }

  @Test
  public void testKeyDiffersForTemplates() throws Exception {
    Artifact outputArtifact2 =
        ActionsTestUtil.createArtifact(
            outputRoot, scratch.resolve("/workspace/out/destination.txt"));
    TemplateExpansionAction a = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact, Template.forString(TEMPLATE),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);
    TemplateExpansionAction b = new TemplateExpansionAction(NULL_ACTION_OWNER,
         outputArtifact2, Template.forString(TEMPLATE + " "),
         ImmutableList.of(Substitution.of("%key%", "foo")), false);

    assertThat(computeKey(a)).isNotEqualTo(computeKey(b));
  }

  private TemplateExpansionAction createWithArtifact() {
    return createWithArtifact(substitutions);
  }

  private TemplateExpansionAction createWithArtifact(List<Substitution> substitutions) {
    TemplateExpansionAction result = new TemplateExpansionAction(
        NULL_ACTION_OWNER, inputArtifact, outputArtifact, substitutions, false);
    return result;
  }

  private ActionExecutionContext createContext(Executor executor) {
    return new ActionExecutionContext(
        executor,
        /* inputMetadataProvider= */ null,
        ActionInputPrefetcher.NONE,
        actionKeyContext,
        /* outputMetadataStore= */ null,
        /* rewindingEnabled= */ false,
        LostInputsCheck.NONE,
        new FileOutErr(),
        new StoredEventHandler(),
        /* clientEnv= */ ImmutableMap.of(),
        /* actionFileSystem= */ null,
        DiscoveredModulesPruner.DEFAULT,
        SyscallCache.NO_CACHE,
        ThreadStateReceiver.NULL_INSTANCE);
  }

  private void executeTemplateExpansion(String expected) throws Exception {
    executeTemplateExpansion(expected, substitutions);
  }

  private void executeTemplateExpansion(String expected, List<Substitution> substitutions)
      throws Exception {
    Executor executor = new TestExecutorBuilder(fileSystem, directories).build();
    ActionResult unused = createWithArtifact(substitutions).execute(createContext(executor));
    String actual = FileSystemUtils.readContent(output, StandardCharsets.UTF_8);
    assertThat(actual).isEqualTo(expected);
  }

  @Test
  public void testArtifactTemplateHasInput() {
    assertThat(createWithArtifact().getInputs().toList()).containsExactly(inputArtifact);
  }

  @Test
  public void testArtifactTemplateHasOutput() {
    assertThat(createWithArtifact().getOutputs()).containsExactly(outputArtifact);
  }

  @Test
  public void testArtifactTemplateExpansion() throws Exception {
    // The trailing "" is needed because scratch.overwriteFile implicitly appends "\n".
    String expected = Joiner.on('\n').join("key=foo", "value=bar", "");
    executeTemplateExpansion(expected);
  }

  @Test
  public void testWithSpecialCharacters() throws Exception {
    // We have to overwrite the artifacts since we need our template in "inputs"
    createArtifacts(SPECIAL_CHARS + "%key%");

    // scratch.overwriteFile appends a newline, so we need an additional \n here
    String expected = String.format("%s%s\n", SPECIAL_CHARS, SPECIAL_CHARS);

    executeTemplateExpansion(
        expected,
        ImmutableList.of(
            Substitution.of("%key%", StringEncoding.unicodeToInternal(SPECIAL_CHARS))));
  }

  @Test
  public void testExpanderHandlesCascadesSeamBridgingAndPreemption() throws Exception {
    // Firewall-isolated interior cascade pre-expanded in a single pass.
    assertThat(
            TemplateExpander.expand(
                "x = %A%, y = %B%",
                ImmutableList.of(
                    Substitution.of("%A%", "%B%+1"),
                    Substitution.of("%B%", "42"),
                    Substitution.of("%C%", "unused"))))
        .isEqualTo("x = 42+1, y = 42");

    // Cascaded match at rank 1 preempts untouched match at rank 2 ("X_ac" -> "a_ac" -> "Wc").
    assertThat(
            TemplateExpander.expand(
                "X_ac",
                ImmutableList.of(
                    Substitution.of("X", "a"),
                    Substitution.of("a_a", "W"),
                    Substitution.of("ac", "Z"))))
        .isEqualTo("Wc");

    // Adjacent replacements combine to trigger a later rank ("XY" -> "ab" -> "Z").
    assertThat(
            TemplateExpander.expand(
                "XY",
                ImmutableList.of(
                    Substitution.of("X", "a"),
                    Substitution.of("Y", "b"),
                    Substitution.of("ab", "Z"))))
        .isEqualTo("Z");

    // Deletion bridges outer characters into a later match ("fooXbar" -> "foobar" -> "Z").
    assertThat(
            TemplateExpander.expand(
                "fooXbar",
                ImmutableList.of(
                    Substitution.of("X", ""),
                    Substitution.of("Y", "unused"),
                    Substitution.of("foobar", "Z"))))
        .isEqualTo("Z");

    // Mixed firewall-isolated and seam-cascading occurrences of the same key without double
    // expansion ("!X! X_b" -> "!a! a_b" -> "!b! b_b" -> "!b! Z", where later rank b->Q must not
    // re-expand pre-cascaded "!b!").
    List<Substitution> mixedCascadeSubs =
        ImmutableList.of(
            Substitution.of("X", "a"),
            Substitution.of("a", "b"),
            Substitution.of("b_b", "Z"),
            Substitution.of("b", "Q"));
    assertThat(TemplateExpander.expand("!X! X_b", mixedCascadeSubs))
        .isEqualTo(expandReferenceSequential("!X! X_b", mixedCascadeSubs));
  }

  @Test
  public void testExpanderRespectsOverlapsAndDuplicateKeys() throws Exception {
    // Partial, prefix, and suffix overlaps across > 8 keys (exercising Aho-Corasick path).
    List<Substitution> subs =
        ImmutableList.of(
            Substitution.of("$FOO", "1"),
            Substitution.of("$FOO_BAR", "2"),
            Substitution.of("MY_VAR", "3"),
            Substitution.of("VAR", "4"),
            Substitution.of("K5", "V5"),
            Substitution.of("K6", "V6"),
            Substitution.of("K7", "V7"),
            Substitution.of("K8", "V8"),
            Substitution.of("K9", "V9"),
            Substitution.of("K9", "DUPLICATE_IGNORED"));
    String tpl = "$FOO_BAR $FOO MY_VAR VAR K9";
    assertThat(TemplateExpander.expand(tpl, subs))
        .isEqualTo(expandReferenceSequential(tpl, subs));
  }

  @Test
  public void testExpanderEvaluatesComputedSubstitutionOnce() throws Exception {
    for (String tpl : new String[] {"{K}-{K}-{K}", "no-matches", ""}) {
      AtomicInteger evalCount = new AtomicInteger(0);
      Substitution countingSub =
          new Substitution.ComputedSubstitution("{K}") {
            @Override
            public String getValue() {
              evalCount.incrementAndGet();
              return "V";
            }
          };

      List<Substitution> subs =
          ImmutableList.of(
              countingSub, Substitution.of("{O1}", "1"), Substitution.of("{O2}", "2"));
      String actual = TemplateExpander.expand(tpl, subs);
      assertThat(evalCount.get()).isEqualTo(1);
      assertThat(actual).isEqualTo(expandReferenceSequential(tpl, subs));
    }
  }

  @Test
  public void testExpanderRandomOracleEquivalence() throws Exception {
    for (int len : new int[] {100, 9000}) {
      String longA = "a".repeat(len);
      String longB = "a".repeat(len - 1) + "b";
      String tpl = longA + "b";
      List<Substitution> subs =
          ImmutableList.of(
              Substitution.of(longB, "SECOND"),
              Substitution.of(longA, "FIRST"),
              Substitution.of("ab", "TINY"));
      assertThat(TemplateExpander.expand(tpl, subs))
          .isEqualTo(expandReferenceSequential(tpl, subs));
    }

    // Property test across 5,000 random & adversarial cases (covering 0, 1, 2, <= 8 SIMD path,
    // > 8 Aho-Corasick path, binary 0x00/0xFF, > 0xFF chars, empty keys, duplicate keys, and
    // multi-hop cascades).
    Random rng = new Random(12345);
    String[] alphabets = {"ab", "abc", "abcd_", "01\u0000\u00ff\u0160"};
    for (int tc = 0; tc < 5000; tc++) {
      String alpha = alphabets[tc % alphabets.length];
      int tLen = rng.nextInt(100);
      StringBuilder tb = new StringBuilder(tLen);
      for (int i = 0; i < tLen; i++) {
        tb.append(alpha.charAt(rng.nextInt(alpha.length())));
      }
      String tpl = tb.toString();

      int m = rng.nextInt(16);
      List<Substitution> subs = new ArrayList<>(m);
      for (int i = 0; i < m; i++) {
        int kLen = rng.nextInt(7);
        StringBuilder kb = new StringBuilder(kLen);
        for (int j = 0; j < kLen; j++) {
          kb.append(alpha.charAt(rng.nextInt(alpha.length())));
        }
        int vLen = rng.nextInt(14);
        StringBuilder vb = new StringBuilder(vLen);
        for (int j = 0; j < vLen; j++) {
          vb.append(alpha.charAt(rng.nextInt(alpha.length())));
        }
        subs.add(Substitution.of(kb.toString(), vb.toString()));
      }

      assertThat(TemplateExpander.expand(tpl, subs))
          .isEqualTo(expandReferenceSequential(tpl, subs));
    }
  }

  /** Reference sequential multi-pass oracle matching legacy LocalTemplateExpansionStrategy. */
  private static String expandReferenceSequential(String template, List<Substitution> subs)
      throws EvalException, InterruptedException {
    String cur = template;
    for (Substitution sub : subs) {
      String key = sub.getKey();
      String val = sub.getValue();
      if (!key.isEmpty()) {
        cur = cur.replace(key, val);
      }
    }
    return cur;
  }

  private String computeKey(TemplateExpansionAction action)
      throws EvalException, InterruptedException {
    Fingerprint fp = new Fingerprint();
    action.computeKey(actionKeyContext, /* inputMetadataProvider= */ null, fp);
    return fp.hexDigestAndReset();
  }
}
