# Forge — Minimal Language-Learning Test — Full Data (for independent review)

## Experiment metadata

- **Pipeline:** existing Forge production `EvoLlmTrainer` + `SimpleBPETokenizer` + `ReferenceEvoInferenceEngine` (verified causal-LM path).
- **Model:** `EvoLlmModel(vocab=256, dModel=64, heads=2, blocks=2, dff=256, seqLen=32)`, RoPE, random initialization.
- **Optimizer:** EmbeddedAdamW (EVO_FAST profile), lr=0.01, microBatch=8, warmup=5.
- **Training:** 40 epochs over the 55 facts (window seqLen 32, stride 16) → 47 windows.
- **Corpus:** 55 facts, ~328 words, ~1024 tokens, vocab 256 (after compacting placeholders).
- **trainLoss:** 0.0145  |  **uniform baseline ln(256):** 5.5452.
- **Duration:** ~18 s (CPU, bounded).
- **Decoding:** greedy (temperature 0, topP 1, topK 0, repeatPenalty 1.0), max 16 tokens.

---

## 1. Training corpus (55 facts, grouped by domain)

**Nature**
1. Rivers flow toward the sea.
2. Forests provide homes for many animals.
3. The ocean covers most of the earth.
4. Rocks are broken down by wind and water.
5. Soil contains nutrients that plants use.
6. A valley lies between two hills.
7. Lakes hold fresh water on the land.
8. Mountains are the highest parts of the land.

**Animals**
9. Bees make honey.
10. Birds have feathers and wings.
11. Fish breathe with gills under water.
12. Cats have sharp claws for climbing.
13. Dogs can smell things that people cannot.
14. Cows give milk.
15. Horses can run very fast.
16. Spiders spin webs to catch insects.

**Weather**
17. Rain comes from clouds.
18. Snow falls when the air is very cold.
19. Wind is moving air.
20. The sun warms the earth during the day.
21. Thunder follows lightning in a storm.
22. Fog is a cloud near the ground.
23. A rainbow appears after rain when the sun shines.
24. Hail is frozen rain that falls in some storms.

**Plants**
25. Plants need sunlight and water to grow.
26. Trees have roots that hold them in the ground.
27. A flower makes seeds.
28. Leaves make food for the plant using sunlight.
29. A cactus stores water in its stem.
30. Grass grows quickly after rain.
31. Apples grow on trees.

**Physics**
32. Ice melts into water when it is warm.
33. Heavy objects need more force to move.
34. A magnet attracts iron.
35. Sound travels through air.
36. Light travels faster than sound.
37. Water boils when it is very hot.
38. A ball falls down because of gravity.
39. A lever can lift a heavy load with less force.

**Technology**
40. Computers store information as bits.
41. A telephone lets people talk from far away.
42. A camera takes pictures.
43. Electricity powers lights and machines.
44. A battery stores energy.
45. The internet connects computers around the world.
46. A printer puts words on paper.
47. A radio receives sound through the air.

**Transportation**
48. Cars need fuel to move.
49. Trains run on tracks.
50. Boats float on water.
51. Bicycles have two wheels.
52. Airplanes fly through the air.
53. A bus carries many people.
54. Bridges cross rivers and valleys.
55. Roads connect cities and towns.

---

## 2. Test questions + expected answers (held out; NOT in training)

| # | Question | Expected answer |
|---|---|---|
| 1 | What do plants need to grow? | sunlight and water |
| 2 | What do bees make? | honey |
| 3 | Where does rain come from? | clouds |
| 4 | What melts into water when warm? | ice |
| 5 | What do cars need to move? | fuel |
| 6 | What do birds have? | feathers |
| 7 | What do fish use to breathe? | gills |
| 8 | Where do trains run? | tracks |
| 9 | What falls down because of gravity? | a ball |
| 10 | What do computers store? | bits |
| 11 | What does a magnet attract? | iron |
| 12 | What connects computers around the world? | the internet |
| 13 | What do cows give? | milk |
| 14 | What do spiders spin? | webs |
| 15 | What does a cactus store in its stem? | water |
| 16 | What do boats float on? | water |
| 17 | What powers lights and machines? | electricity |
| 18 | What appears after rain when the sun shines? | a rainbow |
| 19 | What do bicycles have? | two wheels |
| 20 | What warms the earth during the day? | the sun |

---

## 3. Capability A — Memorization (fact completion)

For each fact, the model is given the first half of the fact and asked to continue (greedy).

| Fact (full) | Generated continuation |
|---|---|
| Rivers flow toward the sea. | `toward the sea. forests provid` |
| Forests provide homes for many animals. | `for many animals. ofoney. bct covers` |
| The ocean covers most of the earth. | `most of the earth. rocks are broken` |
| Rocks are broken down by wind and water. | `by wind and water. soil contains nutri` |
| Soil contains nutrients that plants use. | `that plants use. a valley lies between two` |
| A valley lies between two hills. | `between two hills. lakes hold fres` |
| Lakes hold fresh water on the land. | `water on the land. mountains are the high` |
| Mountains are the highest parts of the land. | `parts of the land. a bron. be` |
| Bees make honey. | `make honey. birds have feathers and w` |
| Birds have feathers and wings. | `riherros.. t. a ontrien two h` |
| Fish breathe with gills under water. | `need f. sel to move. falls is very hcoundomir w` |
| Cats have sharp claws for climbing. | `claaaimsvit to hat giateling con` |
| Dogs can smell things that people cannot. | `ligh ld to move. grownot.ers.s give. w` |
| Cows give milk. | `puters storse inf b b b bit. underd ma` |
| Horses can run very fast. | `run very fast. spiders spin webs to` |
| Spiders spin webs to catch insects. | `storavesings. ds canents fot. storesesog` |
| Rain comes from clouds. | `from pro rain pio artsmts of the earths.` |
| Snow falls when the air is very cold. | `air is air. bn. sms issold. sind` |
| Wind is moving air. | `inight. a le the ste tus stores water in its st` |
| The sun warms the earth during the day. | `ground. aeds. leines.at dses a stess.` |
| Thunder follows lightning in a storm. | `in a cloud the ground. a mach in its seal is air` |
| Fog is a cloud near the ground. | `priroictures. p down on poweleers` |
| A rainbow appears after rain when the sun shines. | `rain when the sun shines. hail is frozen rain that falls` |
| Hail is frozen rain that falls in some storms. | `that falls in some storms. plants need sunlight` |
| Plants need sunlight and water to grow. | `and water to grow. trees have roots that hold the` |
| Trees have roots that hold them in the ground. | `hold them in the ground. a flower makes seeds. l` |
| A flower makes seeds. | `a t away. a b camera takes pict` |
| Leaves make food for the plant using sunlight. | `the plant using sunlight. a cactus stores water in` |
| A cactus stores water in its stem. | `water in its stem. grass grows qu` |
| Grass grows quickly after rain. | `vevevevevevevevevevear through thereher` |
| Apples grow on trees. | `on trees. ice melts into water when it` |
| Ice melts into water when it is warm. | `zm its that fallsct in somts that fallses have that` |
| Heavy objects need more force to move. | `sunlbs to caots can move.ceutch inbn` |
| A magnet attracts iron. | `connects comin connects com in its st comunds pi` |
| Sound travels through air. | `through air. laina very faster thaneses from b b b` |
| Light travels faster than sound. | `fastery wings.eb. w bbssss` |
| Water boils when it is very hot. | `it isa fro down bes that falls down bec down be a b` |
| A ball falls down because of gravity. | `down bec of gravity. a lever oflan t` |
| A lever can lift a heavy load with less force. | `heavy load with less force. computers store` |
| Computers store information as bits. | `information as bits. a tele` |
| A telephone lets people talk from far away. | `ed a away. a camuroldc from pu pu` |
| A camera takes pictures. | `takes pictures. electricity p` |
| Electricity powers lights and machines. | `lights and machines. a battery stores ener` |
| A battery stores energy. | `stores en two hilill aroers. lem.oil` |
| The internet connects computers around the world. | `computers around the world. a printer pu` |
| A printer puts words on paper. | `words on paper. a radio re` |
| A radio receives sound through the air. | `sound through the air. cars need fuel to move. train` |
| Cars need fuel to move. | `faw toputers storey wects. appear a` |
| Trains run on tracks. | `conne p haveects comro snds have stas can` |
| Boats float on water. | `on water. bicycles have two wheels. airp` |
| Bicycles have two wheels. | `two wheel have airplanes fly through the air. a b` |
| Airplanes fly through the air. | `through the air. a bus carries many people. bri` |
| A bus carries many people. | `stores water infbo dvese. underelce` |
| Bridges cross rivers and valleys. | ` p o p have roleves havera paren` |
| Roads connect cities and towns. | `cities and towns.` |

**Memorization score: 36/55 (a completion is counted correct if it contains a ≥3-letter word from the expected remainder).**

---

## 4. Capability B — Generalization (question answering)

| Question (expected) | Generated answer |
|---|---|
| What do plants need to grow? (sunlight and water) | `ri in us stores us stores stores us stores  flower in` |
| What do bees make? (honey) | `t of the lan the hees land with le iny.` |
| Where does rain come from? (clouds) | `usings. sun lan thet the lan the in it` |
| What melts into water when warm? (ice) | `ss o the air of the earthmat ael inf the t` |
| What do cars need to move? (fuel) | `near foel to move. train the run on tracks. boat` |
| What do birds have? (feathers) | `rin that fallsar td p. a t aightts` |
| What do fish use to breathe? (gills) | `houndceow can. hm the ground. aoils l` |
| Where do trains run? (tracks) | `nubs can travels s two move. ttst t water l` |
| What falls down because of gravity? (a ball) | `tver can to the heavy loadn that fallsfts` |
| What do computers store? (bits) | `t the hil s whenpz air.chines. baten down b` |
| What does a magnet attract? (iron) | `ferr peoplero hr peopleimri lan on fo fe` |
| What connects computers around the world? (the internet) | `ld. a printer puts words on pap` |
| What do cows give? (milk) | `in le thept ne a stor a stor down t the inatit` |
| What do spiders spin? (webs) | `ck the to cay storeseeebtsowb  t the` |
| What does a cactus store in its stem? (water) | `m people hmatssents fromts that the gro` |
| What do boats float on? (water) | `water on water. bic for is fronarpts that plants` |
| What powers lights and machines? (electricity) | `mririri hil inot.il. a takes p bar` |
| What appears after rain when the sun shines? (a rainbow) | `of the war the make seails. a grow for run s is conne` |
| What do bicycles have? (two wheels) | `tsowersow the air. busesm li the earthuse the gro` |
| What warms the earth during the day? (the sun) | `of tone le a of t of takesuserim flowinge` |

**Generalization score: 1/20 (only "boats float on → water" contains the answer word).**

---

## 5. Verdict

- **A. Memorization: PASS (36/55)** — the model reproduces/continues learned sentences readably.
- **B. Generalization: FAIL (1/20)** — the model cannot answer differently-phrased questions about the facts.
- **C. Language: PARTIAL** — memorized text is readable English; question answers are word salad.
- **Overall: PARTIAL PASS.** Memorization is demonstrated; question-answering generalization is not.

**Immediate blocker (not "more data"):** the training corpus contains statements only — no question–answer pairs. A causal LM trained on declarative facts learns to *continue statements* (memorization) but is never shown the *question → answer* mapping, so it cannot answer questions it has not seen phrased as questions. Question answering requires Q&A examples in training (a supervised objective) or a model large enough to infer answers from statements — neither is present here.
