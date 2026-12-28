package yt.ren.slate.feature.utility;

import net.minecraft.client.gui.screen.game.inventory.ChestScreen;
import net.minecraft.entity.living.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.locale.I18n;
import yt.ren.slate.core.ClientGameContext;
import yt.ren.slate.core.ClientRuntime;
import yt.ren.slate.event.EventTypes;
import yt.ren.slate.event.Events.ControllerEvent;
import yt.ren.slate.module.Category;
import yt.ren.slate.module.Module;
import yt.ren.slate.module.ModuleId;
import yt.ren.slate.setting.BooleanSetting;
import yt.ren.slate.setting.ScalarSetting;
import yt.ren.slate.ui.SettingsWidgets;

public class ChestStealer extends Module {
    private final ScalarSetting delayAfterOpen = register("delay_after_open", new ScalarSetting("Delay after open", "%.0f ms", 0.0f, 50.0f, 0.0f, 10.0f, 3.0f, 0.0f));
    private final ScalarSetting delayBeforeClose = register("delay_before_close", new ScalarSetting("Delay before close", "%.0f ms", 0.0f, 50.0f, 0.0f, 10.0f, 3.0f, 0.0f));
    private final ScalarSetting speedSetting = register("speed", new ScalarSetting("Speed", "%.1fx", 0.0f, 0.0f, 1.0f, 4.0f, 2.0f, 0.0f));
    private final BooleanSetting smartSpeed = register("smart_speed", new BooleanSetting("Smart speed", 1, 0));
    private final BooleanSetting requireVanillaTitle = register("require_vanilla_title", new BooleanSetting("Vanilla window title", 0, 0));
    private final ScalarSetting maxBlocks = register("max_blocks", new ScalarSetting("Max blocks", "%.0f", 1.0f, 1.0f, 0.0f, 512.0f, 64.0f, 0.0f));
    private final BooleanSetting goldenApples = register("golden_apples", new BooleanSetting("Golden apples", 1, 0));
    private final BooleanSetting goodPotions = register("good_potions", new BooleanSetting("Good potions", 1, 0));

    private final ClientRuntime runtime;

    private ChestScreen activeScreen;
    private int slot;
    private int size;
    private double nextClick;

    public ChestStealer(ClientRuntime runtime) {
        super(ModuleId.CHEST_STEALER, "Chest Stealer", "Automatically loots chests for you.", Category.UTILITY);
        this.runtime = runtime;
    }

    private float speedValue() {
        float speed = speedSetting.get();
        if (!(speed > 0.1f) || speed > 10.0f) {
            return 1.0f;
        }
        return speed;
    }

    private int maxBlockCount() {
        float value = maxBlocks.get();
        if (!(value > 0.0f)) {
            return 0;
        }
        if (value > 2304.0f) {
            value = 2304.0f;
        }
        return (int) value;
    }

    private static boolean isBlockItem(int id) {
        return id > 0 && id < 0x100;
    }

    private static boolean isGoodPotion(int meta) {
        switch (meta & 0xF) {
            case 1:
            case 2:
            case 3:
            case 5:
            case 6:
            case 8:
            case 10:
            case 12:
            case 13:
                return true;
            default:
                return false;
        }
    }

    private static int playerBlockCount(PlayerInventory inventory) {
        int total = 0;
        for (int index = 0; index < 36 && total < 2304; ++index) {
            ItemStack current = inventory.getItem(index);
            if (current == null) {
                continue;
            }
            Item item = current.getItem();
            if (item != null && isBlockItem(Item.getId(item)) && current.size > 0) {
                total += current.size;
            }
        }
        return total;
    }

    private boolean isSpecialItem(ItemStack stack, int blocksInInventory) {
        Item item = stack.getItem();
        if (item == null) {
            return false;
        }
        int id = Item.getId(item);
        if (id == 0x142 || id == 0x1d2) {
            return goldenApples.get();
        }
        if (id == 0x175) {
            return goodPotions.get() && isGoodPotion(stack.metadata);
        }
        if (isBlockItem(id)) {
            int limit = maxBlockCount();
            return limit > 0 && stack.size > 0 && blocksInInventory + stack.size <= limit;
        }
        return false;
    }

    private static int toolScore(ItemStack stack, int[] kindOut) {
        Item item = stack.getItem();
        if (item == null) {
            return -1;
        }
        int id = Item.getId(item);
        int[] info = InventoryManager.classifyTool(id);
        int kind = info[0];
        if (kind == 0) {
            return -1;
        }
        int itemFlag = stack.hasCustomHoverName() ? 1 : 0;
        int score = InventoryManager.scoreCategory(kind, id, stack.metadata, stack.getEnchantments(), itemFlag);
        kindOut[0] = kind;
        return score;
    }

    private static boolean isUpgrade(PlayerInventory inventory, ItemStack stack) {
        int[] kindOut = new int[1];
        int chestScore = toolScore(stack, kindOut);
        int kind = kindOut[0];
        if (kind != 0) {
            int best = 0;
            int[] currentKind = new int[1];
            for (int index = 0; index < 36; ++index) {
                ItemStack current = inventory.getItem(index);
                if (current == null) {
                    continue;
                }
                currentKind[0] = 0;
                int currentScore = toolScore(current, currentKind);
                if (currentKind[0] == kind && currentScore > best) {
                    best = currentScore;
                }
            }
            return chestScore > best;
        }
        for (int armorKind = 0; armorKind < 4; ++armorKind) {
            int upgradeScore = InventoryManager.scoreArmor(stack, armorKind);
            if (upgradeScore == 0) {
                continue;
            }
            ItemStack equipped = inventory.getItem(39 - armorKind);
            int currentScore = equipped != null ? InventoryManager.scoreArmor(equipped, armorKind) : 0;
            if (Integer.compareUnsigned(upgradeScore, currentScore) > 0) {
                return true;
            }
        }
        return false;
    }

    private void update(ControllerEvent event) {
        ClientGameContext c = event.game();
        if (c.player == null || !(c.client.screen instanceof ChestScreen)) {
            activeScreen = null;
            slot = 0;
            size = 0;
            return;
        }
        ChestScreen screen = (ChestScreen) c.client.screen;
        Inventory lower = screen.inventory;
        if (lower == null) {
            return;
        }
        if (requireVanillaTitle.get() && lower instanceof SimpleInventory) {
            String title = ((SimpleInventory) lower).name;
            if (title == null
                    || (!title.equals(I18n.translate("container.chest"))
                    && !title.equals(I18n.translate("container.chestDouble")))) {
                return;
            }
        }
        double now = runtime.clock.now();
        if (screen != activeScreen) {
            activeScreen = screen;
            slot = 0;
            size = 0;
            nextClick = now + (double) delayAfterOpen.get() * 0.05;
        }
        if (now < nextClick) {
            return;
        }
        if (size <= 0) {
            size = lower.getSize();
            if (size <= 0 || size > 54) {
                size = 27;
            }
        }
        PlayerInventory inventory = c.player.inventory;
        int blocksInInventory = maxBlockCount() > 0 ? playerBlockCount(inventory) : 0;
        for (; slot < size; ++slot) {
            ItemStack stack = lower.getItem(slot);
            if (stack == null) {
                continue;
            }
            boolean take = isSpecialItem(stack, blocksInInventory) || isUpgrade(inventory, stack);
            if (!take) {
                continue;
            }
            event.drain = 1;
            screen.clickSlot(null, slot, 0, 1);
            ++slot;
            nextClick = now + 0.05 / (double) speedValue();
            return;
        }
        slot = 0;
        nextClick = now + 0.2;
    }

    @Override
    protected void setup() {
        on(EventTypes.CONTROLLER, this::update);
    }

    @Override
    public void layout(SettingsWidgets w) {
        w.heading("Main");
        w.show(delayAfterOpen);
        w.show(delayBeforeClose);
        w.show(speedSetting);
        w.show(smartSpeed);
        w.show(maxBlocks);
        w.show(goldenApples);
        w.show(goodPotions);
        w.heading("Main");
        w.show(requireVanillaTitle);
    }
}
