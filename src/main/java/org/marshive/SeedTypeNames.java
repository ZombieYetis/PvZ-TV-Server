package org.marshive;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class SeedTypeNames {
    static final int ZOMBIE_SEED_START = 61;
    private static final int LEGACY_EXTENDED_PLANT_START = 200;
    private static final int EXTENDED_PLANT_START = 48;
    private static final int EXTENDED_PLANT_END = 61;
    private static final int FIXED_GRAVESTONE_SEED = 0x1000;
    private static final int FIXED_MOUND_SEED = 0x1001;
    static final int GRAVESTONE_CARD_ID = 0;
    static final int MOUND_CARD_ID = 1;
    static final int LEGACY_GRAVESTONE_SEED = 61;
    static final int LEGACY_MOUND_SEED = 91;
    private static final int LEGACY_ZOMBIE_SHUFFLE_SEED = 113;

    private static final int ZOMBIE_CARD_FLAG = 0x20000000;
    private static final int MIND_CONTROLLED_CARD_FLAG = 0x40000000;
    private static final int ZOMBIE_CARD_FLAGS = ZOMBIE_CARD_FLAG | MIND_CONTROLLED_CARD_FLAG;
    private static final int ZOMBIE_CARD_FLAG_16 = 0x2000;
    private static final int MIND_CONTROLLED_CARD_FLAG_16 = 0x4000;
    private static final int ZOMBIE_CARD_FLAGS_16 = ZOMBIE_CARD_FLAG_16 | MIND_CONTROLLED_CARD_FLAG_16;
    // Indexed by native ZombieType. Zero means no corresponding TV chooser card.
    private static final int[] TV_CARD_BY_ZOMBIE_TYPE = {
            62, 67, 64, 65, 66, 68, 69, 70, 71, 0,   // 0..9
            0, 82, 72, 81, 83, 73, 85, 74, 75, 80,   // 10..19
            76, 77, 78, 79, 84, 110, 63, 86, 109, 87, // 20..29
            88, 89, 90, 111, 92, 93, 94, 0, 95, 96,  // 30..39
            97, 98, 0, 0, 99, 0, 100, 0, 101, 108,  // 40..49
            102, 103, 104, 105, 106, 0               // 50..55
    };
    private static final Map<Integer, String> NON_CHOOSER_NAMES = Map.ofEntries(
            Map.entry(108, "SUPER_NOVA_GARGANTUAR"), Map.entry(109, "WALLNUT_HEAD_ZOMBIE"),
            Map.entry(110, "DR_ZOMBOSS"), Map.entry(111, "REDEYE_GARGANTUAR_ZOMBIE"),
            Map.entry(ZOMBIE_CARD_FLAG | 9, "BACKUP_DANCER"), Map.entry(ZOMBIE_CARD_FLAG | 10, "DUCKY_TUBE_ZOMBIE"),
            Map.entry(ZOMBIE_CARD_FLAG | 37, "BACKUP_JACKSON"), Map.entry(ZOMBIE_CARD_FLAG | 42, "ZOMBLOB_MIDDLE"),
            Map.entry(ZOMBIE_CARD_FLAG | 43, "ZOMBLOB_SMALL"), Map.entry(ZOMBIE_CARD_FLAG | 45, "GIGA_IMP"),
            Map.entry(ZOMBIE_CARD_FLAG | 47, "DOG"), Map.entry(ZOMBIE_CARD_FLAG | 55, "PIGEON"));

    private static final Map<Integer, String> KEYS = new HashMap<>();
    private static final Map<String, String> ZH = new HashMap<>();

    static {
        put(0, "PEASHOOTER");
        put(1, "SUNFLOWER");
        put(2, "CHERRY_BOMB");
        put(3, "WALL_NUT");
        put(4, "POTATO_MINE");
        put(5, "SNOW_PEA");
        put(6, "CHOMPER");
        put(7, "REPEATER");
        put(8, "PUFF_SHROOM");
        put(9, "SUN_SHROOM");
        put(10, "FUME_SHROOM");
        put(11, "GRAVE_BUSTER");
        put(12, "HYPNO_SHROOM");
        put(13, "SCAREDY_SHROOM");
        put(14, "ICE_SHROOM");
        put(15, "DOOM_SHROOM");
        put(16, "LILY_PAD");
        put(17, "SQUASH");
        put(18, "THREEPEATER");
        put(19, "TANGLE_KELP");
        put(20, "JALAPENO");
        put(21, "SPIKEWEED");
        put(22, "TORCHWOOD");
        put(23, "TALL_NUT");
        put(24, "SEA_SHROOM");
        put(25, "PLANTERN");
        put(26, "CACTUS");
        put(27, "BLOVER");
        put(28, "SPLIT_PEA");
        put(29, "STARFRUIT");
        put(30, "PUMPKIN");
        put(31, "MAGNET_SHROOM");
        put(32, "CABBAGE_PULT");
        put(33, "FLOWER_POT");
        put(34, "KERNEL_PULT");
        put(35, "COFFEE_BEAN");
        put(36, "GARLIC");
        put(37, "UMBRELLA_LEAF");
        put(38, "MARIGOLD");
        put(39, "MELON_PULT");
        put(40, "GATLING_PEA");
        put(41, "TWIN_SUNFLOWER");
        put(42, "GLOOM_SHROOM");
        put(43, "CATTAIL");
        put(44, "WINTER_MELON");
        put(45, "GOLD_MAGNET");
        put(46, "SPIKEROCK");
        put(47, "COB_CANNON");
        put(48, "IMITATER");
        put(50, "EXPLODE_O_NUT");
        put(51, "GIANT_WALLNUT");
        put(52, "SPROUT");
        put(53, "REPEATER");
        put(55, "BEGHOULED_SHUFFLE");
        put(56, "BEGHOULED_CRATER");
        put(57, "SLOT_MACHINE_SUN");
        put(58, "SLOT_MACHINE_DIAMOND");
        put(59, "ZOMBIQUARIUM_SNORKLE");
        put(60, "ZOMBIQUARIUM_TROPHY");
        put(61, "ZOMBIE_GRAVESTONE");
        put(62, "ZOMBIE");
        put(63, "TRASHCAN_ZOMBIE");
        put(64, "CONEHEAD_ZOMBIE");
        put(65, "POLE_VAULTING_ZOMBIE");
        put(66, "BUCKETHEAD_ZOMBIE");
        put(67, "FLAG_ZOMBIE");
        put(68, "NEWSPAPER_ZOMBIE");
        put(69, "SCREEN_DOOR_ZOMBIE");
        put(70, "FOOTBALL_ZOMBIE");
        put(71, "DANCING_ZOMBIE");
        put(72, "ZOMBONI");
        put(73, "JACK_IN_THE_BOX_ZOMBIE");
        put(74, "DIGGER_ZOMBIE");
        put(75, "POGO_ZOMBIE");
        put(76, "BUNGEE_ZOMBIE");
        put(77, "LADDER_ZOMBIE");
        put(78, "CATAPULT_ZOMBIE");
        put(79, "GARGANTUAR");
        put(80, "ZOMBIE_YETI");
        put(81, "ZOMBIE_BOBSLED_TEAM");
        put(82, "SNORKEL_ZOMBIE");
        put(83, "DOLPHIN_RIDER_ZOMBIE");
        put(84, "IMP");
        put(85, "BALLOON_ZOMBIE");
        put(86, "PEA_HEAD_ZOMBIE");
        put(87, "JALAPENO_HEAD_ZOMBIE");
        put(88, "GATLING_HEAD_ZOMBIE");
        put(89, "SQUASH_HEAD_ZOMBIE");
        put(90, "TALLNUT_HEAD_ZOMBIE");
        put(91, "ZOMBIE_MOUND");
        put(92, "GIGA_FOOTBALL_ZOMBIE");
        put(93, "SUPER_FAN_IMP");
        put(94, "JACKSON_ZOMBIE");
        put(95, "GIGA_POLE_VAULTING_ZOMBIE");
        put(96, "SUNDAY_EDITION_ZOMBIE");
        put(97, "EXPLORER_ZOMBIE");
        put(98, "ZOMBLOB");
        put(99, "GIGA_GARGANTUAR");
        put(100, "DOGWALKER_ZOMBIE");
        put(101, "TELEPORTATION_ZOMBIE");
        put(102, "CROSSING_GUARD_ZOMBIE");
        put(103, "SCIENTIST_ZOMBIE");
        put(104, "GRAVEDIGGER_ZOMBIE");
        put(105, "SKELETON_ZOMBIE");
        put(106, "PIGEON_FEEDER_ZOMBIE");
        // Only add cards below the game's EXTENDED_NUM_ZOMBIE_SEEDS_IN_CHOOSER.
        put(200, "ICEBERG_LETTUCE");
        put(201, "BLOOMERANG");
        put(202, "BONK_CHOY");
        put(203, "CELERY_STALKER");
        put(204, "SPORE_SHROOM");
        put(205, "SWEET_POTATO");
        put(206, "CHILLY_PEPPER");
        put(207, "SUN_BEAN");
        put(208, "PEANUT");
        put(209, "ENDURIAN");
        put(210, "RED_STINGER");
        put(211, "LIGHTNING_REED");
        put(212, "CHILI_BEAN");
        put(213, "SNAPDRAGON");
        // Stop before EXTENDED_NUM_SEEDS_IN_CHOOSER; hidden plants are excluded.

        loadLocalizedResource("/LawnStrings.txt");
        loadLocalizedResource("/AddonStrings.txt");
        loadLocalizedStrings("LawnStrings.txt");
        loadLocalizedStrings("AddonStrings.txt");
        loadLocalizedStrings("target" + File.separator + "LawnStrings.txt");
        loadLocalizedStrings("target" + File.separator + "AddonStrings.txt");
        loadLocalizedStrings("data" + File.separator + "LawnStrings.txt");
        loadLocalizedStrings("data" + File.separator + "AddonStrings.txt");
        System.out.println("[SEED_I18N] loaded zh entries: " + ZH.size());
    }

    private SeedTypeNames() {
    }

    static String nameOf(int seedType) {
        String key = KEYS.get(seedType);
        return key != null ? key : NON_CHOOSER_NAMES.getOrDefault(seedType, "UnknownSeed");
    }

    static String zhNameOf(int seedType) {
        String key = nameOf(seedType);
        String zh = ZH.get(key);
        return (zh == null || zh.trim().isEmpty()) ? key : zh.trim();
    }

    static boolean isPlantSeed(int seedType) {
        return seedType >= 0 && seedType < 255 && !isZombieSeed(seedType);
    }

    static boolean isZombieSeed(int seedType) {
        return (seedType >= ZOMBIE_SEED_START && seedType < LEGACY_EXTENDED_PLANT_START)
                || (seedType >= ZOMBIE_CARD_FLAG && seedType < ZOMBIE_CARD_FLAG + TV_CARD_BY_ZOMBIE_TYPE.length);
    }

    enum Category { PLANT, ZOMBIE, SPECIAL }

    record Card(Category category, int id) implements Comparable<Card> {
        @Override public int compareTo(Card other) {
            int c = category.compareTo(other.category);
            return c != 0 ? c : Integer.compare(id, other.id);
        }

        String side() {
            return switch (category) {
                case PLANT -> "PLANT";
                case ZOMBIE -> "ZOMBIE";
                case SPECIAL -> id == GRAVESTONE_CARD_ID || id == MOUND_CARD_ID ? "ZOMBIE" : "PLANT";
            };
        }

        // The bundled name catalog still uses TV IDs.
        int catalogId() {
            if (category == Category.PLANT && id >= EXTENDED_PLANT_START && id <= EXTENDED_PLANT_END)
                return LEGACY_EXTENDED_PLANT_START + id - EXTENDED_PLANT_START;
            if (category == Category.SPECIAL) {
                if (id == GRAVESTONE_CARD_ID) return LEGACY_GRAVESTONE_SEED;
                if (id == MOUND_CARD_ID) return LEGACY_MOUND_SEED;
            }
            if (category != Category.ZOMBIE) return id;
            int legacy = TV_CARD_BY_ZOMBIE_TYPE[id];
            return legacy == 0 ? ZOMBIE_CARD_FLAG | id : legacy;
        }

        String key() { return category.name() + ":" + id; }
        String name() { return nameOf(catalogId()); }
        String zhName() { return zhNameOf(catalogId()); }
    }

    static Card parseCardKey(String key) {
        int i = key.indexOf(':');
        return new Card(Category.valueOf(key.substring(0, i)), Integer.parseInt(key.substring(i + 1)));
    }

    static boolean isLegacyExtendedPlant(int id) {
        return id >= LEGACY_EXTENDED_PLANT_START && id <= LEGACY_EXTENDED_PLANT_START + EXTENDED_PLANT_END - EXTENDED_PLANT_START;
    }

    // Old TV uploads and pre-migration database rows use the catalog IDs.
    static Card legacyCard(int id) {
        if (id == LEGACY_GRAVESTONE_SEED) return new Card(Category.SPECIAL, GRAVESTONE_CARD_ID);
        if (id == LEGACY_MOUND_SEED) return new Card(Category.SPECIAL, MOUND_CARD_ID);
        if (id == LEGACY_ZOMBIE_SHUFFLE_SEED) return null;
        for (int type = 0; id > 0 && type < TV_CARD_BY_ZOMBIE_TYPE.length; type++) {
            if (TV_CARD_BY_ZOMBIE_TYPE[type] == id) return zombieCard(type);
        }
        Card tagged = taggedZombie(id, ZOMBIE_CARD_FLAG, MIND_CONTROLLED_CARD_FLAG);
        if (tagged != null) return tagged;
        if (isLegacyExtendedPlant(id))
            return new Card(Category.PLANT, EXTENDED_PLANT_START + id - LEGACY_EXTENDED_PLANT_START);
        return new Card(id >= 0 && id < EXTENDED_PLANT_START ? Category.PLANT : Category.SPECIAL, id);
    }

    static Card settlementCard(int id, boolean nativeIds, long version) {
        if (id < 0) return null;
        if (usesShortCardIds(version)) {
            if ((id & ZOMBIE_CARD_FLAGS_16) != 0) return taggedZombie(id, ZOMBIE_CARD_FLAG_16, MIND_CONTROLLED_CARD_FLAG_16);
        } else if ((id & ZOMBIE_CARD_FLAGS) != 0) {
            return taggedZombie(id, ZOMBIE_CARD_FLAG, MIND_CONTROLLED_CARD_FLAG);
        }
        if (!nativeIds) return id < 255 ? legacyCard(id) : null;

        int addedPlants = version == 3230 ? 1 : version >= 3231 ? 2 : 0;
        if (id < 60 + addedPlants) return new Card(Category.PLANT, id);

        if (version >= 3235) {
            if (id == FIXED_GRAVESTONE_SEED) return new Card(Category.SPECIAL, GRAVESTONE_CARD_ID);
            if (id == FIXED_MOUND_SEED) return new Card(Category.SPECIAL, MOUND_CARD_ID);
            // Current clients never upload the unstable enum values after NUM_SEED_TYPES.
            return null;
        }

        // Special cards retain their separate statistical identity.
        int legacy = switch (id - addedPlants) {
            case 62, 63, 64, 65, 67, 68, 69, 70, 71, 72 -> id - addedPlants - 12;
            case 73 -> LEGACY_GRAVESTONE_SEED;
            case 74 -> LEGACY_MOUND_SEED;
            default -> -1;
        };
        return legacy >= 0 ? legacyCard(legacy) : null;
    }

    static Card settlementZombieUsage(int id, boolean nativeIds, long version) {
        if (id < 0) return null;
        if (usesShortCardIds(version) || (id & ZOMBIE_CARD_FLAGS) != 0) return settlementCard(id, nativeIds, version);
        if (nativeIds) {
            Card special = settlementCard(id, true, version);
            if (special != null && special.category() == Category.SPECIAL && "ZOMBIE".equals(special.side())) return special;
            return zombieCard(id);
        }
        if (id >= ZOMBIE_SEED_START && id < LEGACY_EXTENDED_PLANT_START) return settlementCard(id, false, version);
        // The touch client left 34 and 35 reserved for the original enum sentinels.
        if (id == 34 || id == 35) return null;
        return zombieCard(id >= 36 ? id - 2 : id);
    }

    private static boolean usesShortCardIds(long version) {
        return version >= 3233;
    }

    private static Card taggedZombie(int id, int zombieFlag, int controlledFlag) {
        int mask = zombieFlag | controlledFlag;
        int tag = id & mask;
        return tag == zombieFlag || tag == controlledFlag ? zombieCard(id & ~mask) : null;
    }

    private static Card zombieCard(int type) {
        return type >= 0 && type < TV_CARD_BY_ZOMBIE_TYPE.length ? new Card(Category.ZOMBIE, type) : null;
    }

    static Set<Card> knownCards() {
        Set<Card> cards = new java.util.TreeSet<>();
        for (int id : KEYS.keySet()) cards.add(legacyCard(id));
        return cards;
    }

    private static void put(int id, String key) {
        KEYS.put(id, key);
    }

    private static void loadLocalizedStrings(String path) {
        File f = new File(path);
        if (!f.exists()) return;
        String[] charsets = new String[]{"UTF-8", "GBK", "UTF-16LE", "UTF-16"};
        for (String cs : charsets) {
            if (tryLoad(f, cs)) {
                // Overriding bundled entries is a successful load even when the map does not grow.
                System.out.println("[SEED_I18N] loaded from " + f.getPath() + " (" + cs + ")");
                return;
            }
        }
    }

    private static void loadLocalizedResource(String path) {
        try (InputStream input = SeedTypeNames.class.getResourceAsStream(path)) {
            if (input == null) return;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                if (tryLoad(br)) {
                    System.out.println("[SEED_I18N] loaded from classpath " + path);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean tryLoad(File f, String charset) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), charset))) {
            return tryLoad(br);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean tryLoad(BufferedReader br) throws Exception {
        Set<String> touched = new LinkedHashSet<>();
        String currentKey = null;
        String line;
        while ((line = br.readLine()) != null) {
            String t = line.trim();
            if (t.startsWith("\uFEFF")) t = t.substring(1);
            if (t.isEmpty()) continue;
            if (t.startsWith("[") && t.endsWith("]") && t.length() > 2) {
                currentKey = t.substring(1, t.length() - 1).trim();
                continue;
            }
            if (currentKey != null && !t.startsWith("[") && !t.endsWith("]")) {
                ZH.put(currentKey, t);
                touched.add(currentKey);
                currentKey = null;
            }
        }
        return !touched.isEmpty();
    }
}
