/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.nessy.examples.watchman;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.block.Block;
import org.jwcarman.nessy.api.turn.Input;
import org.jwcarman.nessy.api.turn.Turn;
import org.jwcarman.nessy.api.turn.TurnResult;

class ApprovalsNotesTest {

  @Test
  void media_in_a_round_is_noted_as_its_type_and_name() {
    Turn named =
        new Turn(
            new TurnId(1),
            new Input(
                new Seq(1),
                List.of(
                    new Block.Text("look"),
                    Block.Media.of("application/pdf", new byte[] {1}, "q3-report"))),
            List.of(),
            new TurnResult.Answered(List.of(new Block.Text("ok"))));
    Turn unnamed =
        new Turn(
            new TurnId(2),
            new Input(new Seq(3), List.of(Block.Media.of("image/png", new byte[] {1}))),
            List.of(),
            new TurnResult.Answered(List.of(new Block.Text("ok"))));

    assertThat(ApprovalsController.notes(List.of(named, unnamed)))
        .extracting(ApprovalsController.Note::text)
        .containsExactly("look\n[application/pdf \"q3-report\"]", "ok", "[image/png]", "ok");
  }
}
