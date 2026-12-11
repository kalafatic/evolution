package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic, self-contained English-language corpus of coherent explanatory documents
 * across twelve everyday-knowledge domains. Each document has a title and three connected
 * paragraphs that express cause-and-effect, process, conditional and comparison
 * relationships in natural, varied sentences.
 *
 * <p>This is a deliberately SMALL, clean corpus for a bounded language-learning experiment.
 * It is not a large general corpus; its size and limitations are reported, not concealed.</p>
 */
public final class ControlledEnglishCorpus {

    /** A single document: a title and its paragraphs. */
    public static final class Document {
        public final String id;
        public final String domain;
        public final String title;
        public final List<String> paragraphs;
        Document(String id, String domain, String title, String... paragraphs) {
            this.id = id;
            this.domain = domain;
            this.title = title;
            this.paragraphs = List.of(paragraphs);
        }
        public String text() {
            StringBuilder sb = new StringBuilder(title).append("\n\n");
            for (String p : paragraphs) sb.append(p).append("\n\n");
            return sb.toString().trim();
        }
    }

    private ControlledEnglishCorpus() {}

    public static List<Document> documents() {
        List<Document> out = new ArrayList<>();
        out.add(new Document("nat-01", "Nature", "How a River Ecosystem Works",
            "A river ecosystem depends on several interacting factors. The quality of the water influences which plants and animals can live there, and the speed of the current shapes the riverbed over time. Because each factor affects the others, a change in one part of the river can spread through the whole system.",
            "When rainfall increases, more water enters the river and the current becomes faster. The faster water carries small stones and soil downstream, so the riverbed slowly changes shape. If the water carries too much soil, the river becomes cloudy and less sunlight reaches the plants that grow on the bottom.",
            "Fish depend on clean water and on places to hide from predators. Trees along the bank provide shade and keep the water cool during summer. Therefore, removing too many trees can harm the fish even though the water itself looks unchanged. This is why a healthy river needs both the water and the land around it."));
        out.add(new Document("nat-02", "Nature", "The Role of Trees in a Forest",
            "Trees form the foundation of a forest ecosystem. Their leaves capture energy from sunlight, and their roots hold the soil in place. Because trees live for many years, they provide a stable home for birds, insects, and small mammals.",
            "A tree absorbs water from the ground through its roots. The water moves upward through the stem and reaches the leaves, where it is used to make sugars. During this process the tree also releases water vapor into the air, which helps to cool the surrounding forest.",
            "When a large tree falls, it creates an opening in the canopy where sunlight reaches the ground. New plants grow quickly in this opening, and the fallen trunk slowly decays. The decay returns nutrients to the soil, so the forest is able to renew itself over time."));
        out.add(new Document("nat-03", "Nature", "Food Chains and Energy Flow",
            "Every living thing needs energy to survive, and most of that energy comes originally from the sun. Plants capture sunlight and turn it into stored energy, so they are called producers. Animals that eat plants are called consumers because they take energy that other organisms produced.",
            "Energy moves through an ecosystem along a food chain. A plant is eaten by an insect, the insect is eaten by a bird, and the bird may be eaten by a larger predator. At each step some energy is lost as heat, which is why food chains are usually short rather than very long.",
            "When one species in a food chain becomes scarce, the others are affected. If the insect population falls, the birds have less food and their numbers may also fall. This shows that species in an ecosystem do not live independently; they are connected through the flow of energy."));
        out.add(new Document("nat-04", "Nature", "Why Wetlands Are Valuable",
            "A wetland is an area of land that is covered by water for part or all of the year. Wetlands include marshes, swamps, and bogs, and they support a wide variety of plants and animals. Because they hold water, wetlands act like natural sponges that soak up excess rain.",
            "When a river floods, a nearby wetland can absorb much of the extra water and release it slowly. This reduces the damage that floods cause to farms and towns. The wetland also filters the water, because its plants and soil remove sediment and some pollutants as the water passes through.",
            "Although wetlands were once considered wasted land, people now understand their value. They protect communities from flooding, clean water, and provide habitat for wildlife. Therefore, many regions have laws that protect wetlands from being drained or filled in."));
        out.add(new Document("cli-01", "Climate", "How the Water Cycle Works",
            "The water cycle describes how water moves between the ocean, the air, and the land. The sun heats the surface of the ocean and causes water to evaporate, turning liquid water into invisible vapor. This vapor rises into the atmosphere, where it cools and forms clouds.",
            "When the water droplets in a cloud become large enough, they fall back to the ground as rain or snow. Some of this water soaks into the soil, while the rest flows into streams and rivers. Eventually the rivers carry the water back to the ocean, and the cycle begins again.",
            "The water cycle is important because it distributes fresh water across the planet. Regions far from the ocean still receive rain because wind carries moist air over long distances. If the cycle were interrupted, many places would become dry and difficult to live in."));
        out.add(new Document("cli-02", "Climate", "The Difference Between Weather and Climate",
            "Weather and climate are related but not the same thing. Weather describes the conditions in the atmosphere over a short period, such as a single day or week. Climate describes the average weather patterns of a region over many years.",
            "A single hot day does not mean that a region has a hot climate. Climate is measured over decades, so it shows long-term trends rather than short-term events. Because of this, scientists use climate data to understand how a region is changing over time.",
            "Although the weather changes every day, the climate changes more slowly. When scientists say the climate is warming, they mean that the long-term average temperature is rising. This is different from saying that every individual day will be warmer than the day before."));
        out.add(new Document("cli-03", "Climate", "Why Coastal Areas Have Mild Climates",
            "Coastal areas often have milder climates than inland areas at the same latitude. The ocean heats up and cools down more slowly than the land, so it stores warmth during the summer and releases it during the winter. This keeps the nearby land from becoming extremely hot or cold.",
            "During a hot summer day, the land warms faster than the ocean. The warm air over the land rises, and cooler air from the ocean moves in to replace it. This sea breeze brings relief to people who live near the coast.",
            "Inland areas do not benefit from the moderating influence of the ocean. They become hotter in summer and colder in winter because there is no large body of water nearby to store and release heat. This is why two cities at the same latitude can have very different climates."));
        out.add(new Document("cli-04", "Climate", "What Causes Wind",
            "Wind is simply air moving from one place to another. Air moves because of differences in air pressure, which are caused by uneven heating of the earth's surface. The sun warms some areas more than others, and the air above warm areas rises.",
            "When warm air rises, cooler air moves in to fill the space it left behind. This movement of air is what we feel as wind. The greater the difference in pressure between two areas, the stronger the wind will be.",
            "Wind is useful because it can be captured to generate electricity. Wind turbines are placed in windy locations, and the moving air turns their blades. This motion is then converted into electrical energy without burning any fuel."));
        out.add(new Document("agr-01", "Agriculture", "How a Plant Grows From a Seed",
            "A plant begins its life as a seed, which contains a tiny embryo and a store of food. When the seed is planted in moist soil, it absorbs water and begins to swell. The water activates the embryo, which then starts to grow.",
            "The root is the first part to emerge from the seed, and it grows downward to anchor the plant and absorb water. Soon after, a shoot grows upward toward the light. Once the shoot reaches the surface, it produces leaves that can capture sunlight.",
            "As the plant grows, it needs water, light, and nutrients from the soil. If any of these is missing, the plant grows slowly or not at all. Farmers therefore prepare the soil, provide water, and protect young plants from pests."));
        out.add(new Document("agr-02", "Agriculture", "Why Farmers Rotate Their Crops",
            "Crop rotation is the practice of growing different crops in the same field in different years. Farmers use this method because growing the same crop every year removes the same nutrients from the soil. Over time the soil becomes poor and the plants grow poorly.",
            "Different plants use different nutrients, and some plants actually return nutrients to the soil. For example, legumes such as beans and peas add nitrogen, which other crops need. By rotating crops, a farmer can keep the soil healthy without using as much fertilizer.",
            "Crop rotation also helps to control pests and diseases. When a pest that feeds on one crop finds that the crop is not planted the next year, its population falls. Therefore, rotation is a simple and effective way to farm in a sustainable manner."));
        out.add(new Document("agr-03", "Agriculture", "The Importance of Irrigation",
            "Irrigation is the artificial supply of water to crops. In dry regions, rainfall may not be enough for plants to grow well, so farmers bring water from rivers, lakes, or wells. Irrigation allows farming to continue even when the weather is dry.",
            "There are several methods of irrigation. Some farmers flood the fields, while others use pipes or sprinklers to deliver water directly to the plants. Drip irrigation is very efficient because it delivers water slowly to the roots, reducing waste.",
            "Although irrigation increases food production, it must be managed carefully. Too much water can waterlog the soil and damage the roots. Therefore, farmers measure how much water their crops need and supply only that amount."));
        out.add(new Document("agr-04", "Agriculture", "How Bees Help Farms",
            "Bees play a vital role in farming because they pollinate many crops. When a bee visits a flower to collect nectar, pollen sticks to its body. As the bee moves to the next flower, it transfers the pollen, which allows the plant to produce seeds and fruit.",
            "Without pollination, many plants would not produce fruit. Farmers therefore place beehives near their fields to encourage pollination. Crops such as apples, almonds, and berries depend heavily on bees and other pollinators.",
            "Bee populations have declined in some regions, which worries farmers. The loss of bees means fewer flowers are pollinated, so harvests become smaller. This is why protecting bees is important for food production as well as for nature."));
        out.add(new Document("ani-01", "Animals", "Why Birds Migrate",
            "Many birds migrate, which means they travel long distances between their breeding and wintering areas. Birds migrate mainly to find food and suitable temperatures. In winter, insects and plants become scarce in cold regions, so birds move to warmer places.",
            "Migration requires a great deal of energy. Before migrating, birds eat large amounts of food to store energy as fat. Some birds travel thousands of kilometers and must stop to rest and feed along the way.",
            "Birds find their way using several cues. They may use the position of the sun and stars, the earth's magnetic field, or familiar landmarks. Even though the journey is dangerous, migration allows birds to survive seasons that would otherwise be too harsh."));
        out.add(new Document("ani-02", "Animals", "How Animals Adapt to Cold",
            "Animals that live in cold regions have developed many ways to survive low temperatures. Some grow thick fur or feathers that trap warm air close to their bodies. Others store a layer of fat under the skin, which provides insulation and energy.",
            "Some animals avoid the coldest part of winter by hibernating. During hibernation, an animal's body temperature drops and its heartbeat slows, so it uses very little energy. It survives on the fat it stored during the warmer months.",
            "Behavior also helps animals stay warm. Many animals huddle together to share body heat, and some dig burrows below the frost line. These adaptations show that animals respond to their environment in a variety of ways."));
        out.add(new Document("ani-03", "Animals", "The Life of a Honeybee Colony",
            "A honeybee colony is a highly organized society. Each colony has one queen, many female workers, and a smaller number of male drones. The queen lays eggs, while the workers build the comb, collect food, and care for the young.",
            "Workers communicate with each other through a special dance. When a worker finds a good source of nectar, it performs a dance that tells the others the direction and distance to the flowers. This allows the colony to collect food efficiently.",
            "The colony depends on cooperation. If the workers did not share information and divide their tasks, the colony could not survive. This division of labor is one reason why bees are so successful as a species."));
        out.add(new Document("ani-04", "Animals", "Predators and Their Prey",
            "A predator is an animal that hunts and eats other animals, which are called its prey. The relationship between predators and prey is important because it keeps ecosystems in balance. Without predators, prey populations could grow too large and damage their food supply.",
            "Predators are often well adapted for hunting. They may have sharp claws, strong jaws, or excellent eyesight. Prey animals, in turn, have defenses such as speed, camouflage, or the ability to live in groups for protection.",
            "The relationship between predators and prey is not static. When prey become scarce, predator numbers fall, which then allows the prey to recover. This cycle shows how populations of different species are connected through their interactions."));
        out.add(new Document("phy-01", "Physics", "Why a Ball Bounces",
            "When a ball is dropped, it falls because gravity pulls it toward the ground. As it falls, the ball gains speed and therefore gains energy of motion, which is called kinetic energy. When the ball hits the ground, some of this energy is used to squash the ball slightly.",
            "The squashed ball then springs back to its original shape, and this pushes it upward. The ball rises again, but not as high as before. The reason is that some energy is lost during the collision, mostly as heat and sound.",
            "A ball made of a very elastic material loses little energy, so it bounces many times. A ball made of a less elastic material absorbs more energy and stops sooner. This is why different balls bounce to different heights even when dropped from the same height."));
        out.add(new Document("phy-02", "Physics", "How a Lever Makes Work Easier",
            "A lever is a simple machine that consists of a rigid bar resting on a point called a fulcrum. A lever makes work easier by allowing a small force to move a large load. The position of the fulcrum determines how much the force is multiplied.",
            "When the fulcrum is placed close to the load, a small push on the long end of the bar can lift a heavy object. This is how a crowbar works. The trade-off is that the pushing end must move a greater distance than the load.",
            "Levers are used in many everyday tools. Scissors, seesaws, and bottle openers are all examples of levers. Understanding how a lever works helps people design tools that reduce the effort needed to perform tasks."));
        out.add(new Document("phy-03", "Physics", "The Difference Between Heat and Temperature",
            "Heat and temperature are related concepts, but they are not identical. Temperature measures how hot an object is, while heat is the energy that flows from a hotter object to a cooler one. An object can be very hot but contain little heat if it is small.",
            "When two objects of different temperatures touch, heat flows from the warmer object to the cooler one until their temperatures become equal. This is why a hot cup of tea cools down when it is left on a table; the heat moves into the surrounding air.",
            "The amount of heat an object can store depends on its material and its size. A large body of water can store a great deal of heat, which is why the ocean warms and cools slowly. This principle explains many everyday observations about how objects heat up and cool down."));
        out.add(new Document("phy-04", "Physics", "How Sound Travels",
            "Sound is produced when an object vibrates, and those vibrations travel through a medium such as air, water, or a solid. The vibrations push against nearby particles, which then push against their neighbors. In this way, a wave of pressure moves outward from the source.",
            "Sound travels at different speeds through different materials. It moves faster through solids and liquids than through air because the particles are closer together. This is why you can sometimes hear a train by putting your ear to the rail before you hear it through the air.",
            "In a vacuum, where there are no particles, sound cannot travel at all. This is why space is silent even when large events occur. The fact that sound needs a medium is an important principle in understanding how we hear the world around us."));
        out.add(new Document("tec-01", "Technology", "How a Computer Stores Information",
            "A computer stores information as a sequence of binary digits, which are called bits. Each bit can be either zero or one. Groups of bits are combined to represent larger units such as numbers, letters, and images.",
            "Computers use two main types of storage. Memory is fast but loses its contents when the power is turned off, while disk storage is slower but keeps information even without power. Both types are needed for a computer to work well.",
            "When a program saves a file, the computer writes the information to disk storage. Later, when the file is opened again, the computer reads the information back into memory. This process of writing and reading is the basis of how computers manage data."));
        out.add(new Document("tec-02", "Technology", "What an Algorithm Is",
            "An algorithm is a step-by-step set of instructions for solving a problem. Algorithms are used everywhere in computing, from sorting a list of names to finding the shortest route on a map. A good algorithm is clear and produces the correct result.",
            "Different algorithms can solve the same problem, but some are more efficient than others. An efficient algorithm finishes the task using fewer steps, which means it takes less time. Therefore, computer scientists study algorithms to find better ways to solve problems.",
            "Algorithms must be precise because a computer follows instructions literally. If a step is missing or unclear, the computer may produce the wrong result. Writing careful algorithms is therefore an essential skill in programming."));
        out.add(new Document("tec-03", "Technology", "Why Computers Need Security",
            "Computers connected to a network can exchange information quickly, but this also creates risks. Malicious programs and unauthorized users may try to access private data. Computer security is the practice of protecting information from these threats.",
            "One common security measure is the use of passwords. A strong password is long and hard to guess, which makes it difficult for an attacker to gain access. Users are also advised not to share their passwords with others.",
            "Security also involves keeping software up to date. Developers release updates that fix known weaknesses, and installing these updates reduces the risk of attack. Because new threats appear regularly, computer security is an ongoing effort rather than a one-time task."));
        out.add(new Document("tec-04", "Technology", "How the Internet Sends Data",
            "The internet is a global network that connects millions of computers. When you send a message or open a web page, the data is broken into small pieces called packets. Each packet travels across the network and may take a different route to its destination.",
            "At the destination, the packets are reassembled in the correct order to form the original message. If a packet is lost, the receiving computer asks for it to be sent again. This system makes the network reliable even when parts of it fail.",
            "The internet uses addresses to send data to the right place. Each device on the network has a unique address, much like a house has a postal address. This addressing system ensures that information reaches the correct recipient."));
        out.add(new Document("tra-01", "Transportation", "Why Bridges Need Strong Foundations",
            "A bridge carries heavy loads across a gap such as a river or a valley. The weight of the bridge and the vehicles on it is transferred down to the ground through the foundations. If the foundations are weak, the bridge can fail.",
            "Engineers study the ground before building a bridge. They must understand how much weight the soil can support and how the ground may shift over time. In some places, foundations are driven deep into the earth to reach solid rock.",
            "Bridges are also designed to move slightly. They expand in warm weather and contract in cold weather, and they must withstand strong winds. Careful design allows a bridge to remain safe under many different conditions."));
        out.add(new Document("tra-02", "Transportation", "How a Steam Engine Works",
            "A steam engine converts heat energy into motion. Water is heated in a boiler until it becomes steam, and the steam expands and pushes against a piston. The movement of the piston turns a wheel, which can then drive a machine or a vehicle.",
            "The first steam engines were large and inefficient, but they transformed transportation and industry. Trains powered by steam could carry heavy loads over long distances, which was impossible for horse-drawn wagons.",
            "Modern engines still use the same basic idea of converting energy into motion, but they use different fuels and are far more efficient. Understanding the steam engine helps explain how many later machines were developed."));
        out.add(new Document("tra-03", "Transportation", "Why Roads Need Drainage",
            "Roads must be designed so that water does not collect on the surface. Standing water is dangerous because it reduces friction between the tires and the road, which can cause vehicles to skid. Therefore, roads are built with a slight slope and drainage channels.",
            "When rain falls on a road, the water flows toward the edges and into drains. From there it is carried away from the road surface. Good drainage also protects the road itself, because water can damage the material beneath the surface.",
            "Engineers consider the local rainfall when designing drainage. In regions with heavy rain, larger drains and steeper slopes are needed. Proper drainage is an essential part of building safe and durable roads."));
        out.add(new Document("tra-04", "Transportation", "The Purpose of Traffic Lights",
            "Traffic lights control the movement of vehicles and pedestrians at intersections. By giving each direction a turn, they reduce the number of collisions and allow traffic to flow in an orderly way. Without traffic lights, busy intersections would be chaotic and dangerous.",
            "Traffic lights change according to a timed cycle or in response to sensors. Sensors in the road detect waiting vehicles and adjust the timing so that busy directions receive more green time. This makes the system more efficient than a fixed schedule.",
            "Although traffic lights improve safety, they cannot prevent all accidents. Drivers must still pay attention and obey the signals. The combination of well-designed signals and careful driving keeps roads safer for everyone."));
        out.add(new Document("com-01", "Communities", "Why People Form Communities",
            "People have always lived in groups because cooperation provides many benefits. A community can share work, protect its members, and pass knowledge from one generation to the next. Working together allows people to accomplish tasks that would be impossible alone.",
            "Communities develop rules and customs that guide behavior. These shared expectations help people live together peacefully and resolve disagreements. When everyone understands the rules, cooperation becomes easier.",
            "Modern communities are connected in new ways through technology, but the basic reasons for forming communities have not changed. People still come together to share resources, support each other, and build a common future."));
        out.add(new Document("com-02", "Communities", "How Markets Help People Exchange",
            "A market is a place where people exchange goods and services. Farmers bring food to sell, while other people offer tools, clothing, or services. Through exchange, each person can obtain things they need without producing everything themselves.",
            "Prices in a market are influenced by supply and demand. When a good is scarce and many people want it, the price tends to rise. When a good is plentiful, the price tends to fall. This helps balance how much of each good is produced.",
            "Markets also encourage specialization. A person who is skilled at making tools can focus on that work and trade for food instead of growing it. Specialization makes the whole community more productive."));
        out.add(new Document("com-03", "Communities", "The Role of Public Libraries",
            "Public libraries provide free access to books and information for everyone in a community. This is important because not everyone can afford to buy many books. A library allows a person to learn about almost any subject without cost.",
            "Libraries do more than store books. They provide quiet places to study, offer computer access, and organize programs for children and adults. Librarians help people find the information they need.",
            "In the digital age, libraries have changed. Many now lend electronic books and provide online resources. Even as technology changes, the core purpose of a library remains the same: to give everyone access to knowledge."));
        out.add(new Document("com-04", "Communities", "Why Clean Water Matters for Public Health",
            "Access to clean water is essential for public health. Dirty water can carry germs that cause serious illness. Therefore, communities invest in systems that treat water and deliver it safely to homes and schools.",
            "Water treatment usually involves several steps. The water is first filtered to remove particles, and then it is disinfected to kill harmful germs. After treatment, the water is tested to make sure it is safe to drink.",
            "Preventing waterborne illness is far cheaper than treating the sick. This is why clean water and proper sanitation are considered foundations of a healthy community. When clean water is available, children grow healthier and adults can work more productively."));
        out.add(new Document("sci-01", "Science", "How Scientists Test an Idea",
            "Science advances by testing ideas against evidence. A scientist begins with a question and forms a hypothesis, which is a proposed explanation. The hypothesis must be testable, meaning it makes predictions that can be checked by observation or experiment.",
            "An experiment is designed to test the hypothesis under controlled conditions. The scientist changes one factor at a time and observes the results. If the results disagree with the hypothesis, the hypothesis must be revised or rejected.",
            "Repeating an experiment is important because a single result can happen by chance. When other scientists repeat the experiment and obtain the same result, confidence in the conclusion grows. This process makes scientific knowledge reliable."));
        out.add(new Document("sci-02", "Science", "The Importance of Accurate Measurement",
            "Accurate measurement is fundamental to science. When scientists measure something, they record both the value and the unit. Without units, a number is meaningless because it is not clear what is being counted.",
            "Measuring instruments must be used correctly to produce reliable results. A scale must be calibrated, and a thermometer must be read at eye level. Small errors in measurement can lead to wrong conclusions.",
            "Scientists also report the uncertainty in their measurements. No instrument is perfectly precise, so every measurement has some error. Reporting this uncertainty allows other scientists to understand how much confidence to place in a result."));
        out.add(new Document("sci-03", "Science", "What a Control Group Is",
            "In many experiments, scientists compare two groups: an experimental group and a control group. The experimental group receives the treatment being tested, while the control group does not. The control group provides a baseline for comparison.",
            "The two groups must be as similar as possible except for the treatment. If the groups differ in other ways, it becomes difficult to know what caused the results. Therefore, scientists assign subjects to groups carefully, often at random.",
            "By comparing the two groups, a scientist can determine whether the treatment had an effect. If only the experimental group changes, the treatment is likely responsible. The control group is therefore an essential tool in designing reliable experiments."));
        out.add(new Document("sci-04", "Science", "Why Scientific Knowledge Changes",
            "Scientific knowledge is always open to revision. A theory is accepted because it explains the available evidence, but new evidence may require the theory to change. This is a strength of science, not a weakness.",
            "When a better explanation is found, scientists update their understanding. For example, ideas about disease changed completely once germs were discovered. The old ideas were abandoned because they no longer fit the evidence.",
            "The willingness to change in response to evidence is what makes science reliable. Scientific conclusions are always provisional, meaning they are the best explanation available so far. This allows science to make steady progress over time."));
        out.add(new Document("sol-01", "Problem Solving", "How to Solve a Problem Step by Step",
            "A systematic approach helps people solve problems effectively. The first step is to understand the problem clearly, because a solution to the wrong problem is not useful. Once the problem is understood, possible solutions can be listed.",
            "After listing options, each solution is evaluated for its costs and benefits. Some solutions may be fast but expensive, while others may be slow but cheap. Choosing the best option requires weighing these trade-offs carefully.",
            "Finally, the chosen solution is put into action and the result is evaluated. If the result is not satisfactory, the process can be repeated. This cycle of planning, acting, and reviewing helps people solve problems in a reliable way."));
        out.add(new Document("sol-02", "Problem Solving", "Why It Helps to Break a Problem Into Parts",
            "Large problems are often easier to solve when they are divided into smaller parts. Each part can be addressed separately, and the smaller tasks seem less overwhelming. This approach also makes it easier to see which parts are connected.",
            "For example, building a house involves many separate tasks such as laying a foundation, raising walls, and installing a roof. Each task can be planned and completed in turn. By focusing on one part at a time, the whole project becomes manageable.",
            "Dividing a problem also helps people share the work. Different people can work on different parts at the same time. This is why teams often accomplish tasks faster than individuals working alone."));
        out.add(new Document("sol-03", "Problem Solving", "The Value of Planning Ahead",
            "Planning ahead saves time and reduces mistakes. When people think through a task before starting, they can gather the materials they need and avoid surprises. A plan provides a clear path from the beginning of a task to its completion.",
            "Good plans are flexible, however, because conditions can change. If unexpected problems arise, the plan can be adjusted. The goal of planning is not to predict everything but to be prepared for likely difficulties.",
            "Planning is especially important for long projects that involve many steps. A written plan helps people remember what has been done and what remains. This is why experienced workers often spend time planning before they begin."));
        out.add(new Document("sol-04", "Problem Solving", "Learning From Mistakes",
            "Mistakes are a natural part of learning. When something goes wrong, it provides information about what does not work. By examining a mistake carefully, a person can avoid repeating it in the future.",
            "It is important to distinguish between errors that could have been avoided and those that could not. Some mistakes happen because of carelessness, while others happen because the situation was uncertain. Understanding the cause helps prevent future errors.",
            "A culture that punishes every mistake discourages people from trying new things. A culture that treats mistakes as learning opportunities encourages improvement. This is why skilled teams review their work openly and honestly."));
        out.add(new Document("his-01", "History", "How Writing Preserved Knowledge",
            "Before writing was invented, knowledge was passed from person to person by memory and speech. This method could preserve important information, but it was fragile because memories change and details are forgotten. The invention of writing changed this.",
            "Writing allowed people to record information so it could be read by others far away and long after the writer had died. Early writing began as simple marks for counting and trade, and it gradually developed into systems that could express complex ideas.",
            "The ability to record knowledge made societies more capable. Laws, records, and stories could be preserved accurately, and learning could accumulate across generations. Writing is therefore one of the most important inventions in human history."));
        out.add(new Document("his-02", "History", "Why Maps Were Important for Exploration",
            "Maps were essential tools for early explorers. A map showed the shape of the land and the location of rivers, mountains, and settlements. With an accurate map, a traveler could plan a route and avoid dangerous areas.",
            "Early maps were often incomplete and contained errors, because they were based on limited knowledge. As explorers traveled to new places, they added what they learned to the maps. Over time, the maps became more detailed and reliable.",
            "The improvement of maps encouraged further exploration. When sailors knew more about the coastline and the sea, they were willing to travel farther. In this way, maps and exploration advanced together, each supporting the other."));
        out.add(new Document("his-03", "History", "The Development of the Printing Press",
            "Before the printing press, books were copied by hand, which was slow and expensive. Only a small number of people could afford books, and most people had little access to written knowledge. The printing press changed this situation.",
            "The printing press used movable type, which allowed many copies of a page to be produced quickly. Once a page was set, hundreds of identical copies could be printed. This made books far cheaper and more widely available.",
            "The spread of printed books had enormous effects. More people learned to read, and new ideas spread quickly across Europe. The printing press is therefore considered one of the most influential inventions in history."));
        out.add(new Document("his-04", "History", "Why People Built Walls Around Cities",
            "Many ancient cities were surrounded by walls. The walls provided protection against attackers, because it was difficult for an enemy army to climb over a high wall while being fired upon from above. Walls also controlled who entered and left the city.",
            "Building a city wall was a large and expensive project. It required many workers and a great deal of stone or brick. The effort was considered worthwhile because the wall protected the lives and property of everyone inside.",
            "As weapons improved, city walls became less effective. Cannons could knock down walls that had once seemed unbreakable. Over time, cities expanded beyond their old walls, and the walls were often removed or left standing only as historical monuments."));
        out.add(new Document("ene-01", "Energy", "The Difference Between Renewable and Nonrenewable Energy",
            "Energy sources are divided into renewable and nonrenewable types. Renewable sources, such as sunlight and wind, are naturally replenished and do not run out on a human timescale. Nonrenewable sources, such as coal and oil, exist in limited amounts and take millions of years to form.",
            "Nonrenewable fuels are widely used because they store a great deal of energy and are easy to transport. However, burning them releases gases that affect the climate. Renewable sources are cleaner but depend on conditions such as sunshine and wind.",
            "The choice between energy sources involves trade-offs. Renewable energy is better for the environment over the long term, but it can be more expensive to build at first. Understanding these trade-offs helps societies plan their energy future."));
        out.add(new Document("ene-02", "Energy", "How Solar Panels Produce Electricity",
            "A solar panel converts sunlight directly into electricity. It contains many small cells made of a special material that releases electrons when light strikes it. The movement of these electrons is an electric current, which can be used to power devices.",
            "Solar panels work best in strong, direct sunlight, but they still produce some electricity on cloudy days. The amount of electricity depends on the strength of the light and the size of the panel. Large arrays of panels can power many homes.",
            "Solar energy has become cheaper as technology has improved. Because the sun provides energy every day, solar power does not run out. However, storage is needed for the night, since solar panels produce no electricity in darkness."));
        out.add(new Document("ene-03", "Energy", "Why Energy Efficiency Matters",
            "Energy efficiency means using less energy to perform the same task. An efficient device does the same work as an inefficient one while wasting less energy as heat. Improving efficiency reduces costs and lowers the demand for fuel.",
            "Homes and buildings can be made more efficient through better insulation, which keeps heat in during winter and out during summer. Efficient appliances such as refrigerators and lights also reduce energy use. Small improvements add up to large savings.",
            "Energy efficiency is often the cheapest way to reduce environmental impact. Instead of building new power plants, a society can first reduce its energy needs. This is why efficiency is considered a key part of any energy strategy."));
        out.add(new Document("ene-04", "Energy", "How Wind Turbines Generate Power",
            "A wind turbine converts the movement of air into electricity. The wind turns large blades, which are connected to a shaft that spins a generator. The generator then produces an electric current that can be sent to homes and businesses.",
            "Wind turbines are often placed in groups called wind farms, usually in open areas where the wind is strong and steady. The amount of electricity depends on the speed of the wind; stronger winds produce more power.",
            "Wind energy is renewable and produces no pollution while operating. However, the wind does not blow all the time, so wind farms must be combined with other sources or with storage. This is a challenge that engineers continue to work on."));

        return out;
    }

    /** Domain → document-count summary, for the manifest. */
    public static Map<String, Integer> domainDistribution(List<Document> docs) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (Document d : docs) map.merge(d.domain, 1, Integer::sum);
        return map;
    }
}
