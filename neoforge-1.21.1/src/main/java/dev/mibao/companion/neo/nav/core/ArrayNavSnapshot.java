package dev.mibao.companion.neo.nav.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Thread-safe, immutable, section-packed voxel {@link NavSnapshot}.
 *
 * <p>Chunks are 16x16 columns keyed by {@code long chunkKey} stored in an open-addressed table,
 * each holding {@code 16x16x16} sections with a {@code uniformCell} fast path when all 4096 cells
 * in a section match. Lookups use a per-thread single-slot chunk cache for zero-allocation hits.
 */
public final class ArrayNavSnapshot implements NavSnapshot {
  private static final int SECTION_SIZE = 4096;

  private final int minY;
  private final int maxY;
  private final int minSection;
  private final int maxSection;
  private final int borderMinX;
  private final int borderMaxX;
  private final int borderMinZ;
  private final int borderMaxZ;

  private final long[] chunkKeys;
  private final ChunkColumn[] columns;
  private final int tableMask;

  private final ThreadLocal<ChunkCacheSlot> lastChunkCache =
      ThreadLocal.withInitial(ChunkCacheSlot::new);

  private ArrayNavSnapshot(
      int minY,
      int maxY,
      int borderMinX,
      int borderMaxX,
      int borderMinZ,
      int borderMaxZ,
      Map<Long, ChunkColumn> builtColumns) {
    this.minY = minY;
    this.maxY = maxY;
    this.minSection = Math.floorDiv(minY, 16);
    this.maxSection = Math.floorDiv(maxY, 16);
    this.borderMinX = borderMinX;
    this.borderMaxX = borderMaxX;
    this.borderMinZ = borderMinZ;
    this.borderMaxZ = borderMaxZ;

    int cap = 16;
    int needed = Math.max(8, builtColumns.size() * 2);
    while (cap < needed) {
      cap <<= 1;
    }
    this.chunkKeys = new long[cap];
    this.columns = new ChunkColumn[cap];
    this.tableMask = cap - 1;

    for (Map.Entry<Long, ChunkColumn> entry : builtColumns.entrySet()) {
      long key = entry.getKey();
      int slot = mixChunkKey(key) & tableMask;
      while (columns[slot] != null) {
        slot = (slot + 1) & tableMask;
      }
      chunkKeys[slot] = key;
      columns[slot] = entry.getValue();
    }
  }

  public static Builder builder(int minY, int maxY) {
    return new Builder(minY, maxY);
  }

  @Override
  public int minY() {
    return minY;
  }

  @Override
  public int maxY() {
    return maxY;
  }

  @Override
  public int borderMinX() {
    return borderMinX;
  }

  @Override
  public int borderMaxX() {
    return borderMaxX;
  }

  @Override
  public int borderMinZ() {
    return borderMinZ;
  }

  @Override
  public int borderMaxZ() {
    return borderMaxZ;
  }

  @Override
  public boolean isChunkLoaded(int cx, int cz) {
    return findColumn(NavPos.chunkKey(cx, cz)) != null;
  }

  @Override
  public short encodedCell(int x, int y, int z) {
    if (y < minY || y > maxY) {
      return DEFAULT_AIR_CELL;
    }
    ChunkColumn col = findColumn(NavPos.chunkKey(x >> 4, z >> 4));
    if (col == null) {
      return DEFAULT_AIR_CELL;
    }
    int secIdx = Math.floorDiv(y, 16) - minSection;
    if (secIdx < 0 || secIdx >= col.sections.length) {
      return DEFAULT_AIR_CELL;
    }
    Section sec = col.sections[secIdx];
    if (sec == null) {
      return DEFAULT_AIR_CELL;
    }
    if (sec.cells == null) {
      return sec.uniformCell;
    }
    int cellIdx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    return sec.cells[cellIdx];
  }

  private ChunkColumn findColumn(long key) {
    ChunkCacheSlot cache = lastChunkCache.get();
    if (cache.valid && cache.key == key) {
      return cache.column;
    }
    int slot = mixChunkKey(key) & tableMask;
    while (true) {
      ChunkColumn col = columns[slot];
      if (col == null) {
        return null;
      }
      if (chunkKeys[slot] == key) {
        cache.key = key;
        cache.column = col;
        cache.valid = true;
        return col;
      }
      slot = (slot + 1) & tableMask;
    }
  }

  private static int mixChunkKey(long key) {
    long h = key * 0x9E3779B97F4A7C15L;
    return (int) (h ^ (h >>> 32));
  }

  private static final class ChunkCacheSlot {
    long key;
    ChunkColumn column;
    boolean valid;
  }

  private static final class ChunkColumn {
    final Section[] sections;

    ChunkColumn(Section[] sections) {
      this.sections = sections;
    }
  }

  private static final class Section {
    final short uniformCell;
    final short[] cells;

    Section(short uniformCell, short[] cells) {
      this.uniformCell = uniformCell;
      this.cells = cells;
    }
  }

  /** Fluent builder for constructing immutable {@link ArrayNavSnapshot} instances. */
  public static final class Builder {
    private final int minY;
    private final int maxY;
    private final int minSection;
    private final int sectionCount;
    private int borderMinX = NavPos.MIN_X;
    private int borderMaxX = NavPos.MAX_X;
    private int borderMinZ = NavPos.MIN_Z;
    private int borderMaxZ = NavPos.MAX_Z;

    private final Map<Long, MutableSection[]> chunks = new HashMap<>();

    public Builder(int minY, int maxY) {
      if (maxY < minY) {
        throw new IllegalArgumentException("maxY (" + maxY + ") < minY (" + minY + ")");
      }
      this.minY = minY;
      this.maxY = maxY;
      this.minSection = Math.floorDiv(minY, 16);
      this.sectionCount = Math.floorDiv(maxY, 16) - this.minSection + 1;
    }

    public Builder worldBorder(int minX, int maxX, int minZ, int maxZ) {
      if (maxX < minX || maxZ < minZ) {
        throw new IllegalArgumentException("Invalid world border bounds");
      }
      this.borderMinX = minX;
      this.borderMaxX = maxX;
      this.borderMinZ = minZ;
      this.borderMaxZ = maxZ;
      return this;
    }

    public Builder markLoadedChunk(int cx, int cz) {
      chunks.computeIfAbsent(NavPos.chunkKey(cx, cz), ignored -> new MutableSection[sectionCount]);
      return this;
    }

    public Builder markLoadedArea(int minX, int minZ, int maxX, int maxZ) {
      int minCx = minX >> 4;
      int maxCx = maxX >> 4;
      int minCz = minZ >> 4;
      int maxCz = maxZ >> 4;
      for (int cx = minCx; cx <= maxCx; cx++) {
        for (int cz = minCz; cz <= maxCz; cz++) {
          markLoadedChunk(cx, cz);
        }
      }
      return this;
    }

    public Builder setCell(int x, int y, int z, short encoded) {
      if (y < minY || y > maxY) {
        return this;
      }
      long ck = NavPos.chunkKey(x >> 4, z >> 4);
      MutableSection[] secs =
          chunks.computeIfAbsent(ck, ignored -> new MutableSection[sectionCount]);
      int secIdx = Math.floorDiv(y, 16) - minSection;
      MutableSection sec = secs[secIdx];
      if (sec == null) {
        if (encoded == DEFAULT_AIR_CELL) {
          return this;
        }
        sec = new MutableSection(DEFAULT_AIR_CELL);
        secs[secIdx] = sec;
      }
      sec.set(((y & 15) << 8) | ((z & 15) << 4) | (x & 15), encoded);
      return this;
    }

    public Builder setCell(int x, int y, int z, CellKind kind) {
      return setCell(x, y, z, defaultEncodedFor(kind));
    }

    public Builder setCell(int x, int y, int z, CellKind kind, int surfaceTopQ, int flags) {
      return setCell(x, y, z, NavSnapshot.encodeCell(kind, surfaceTopQ, flags));
    }

    public Builder fillBox(
        int minX, int minYBox, int minZ, int maxX, int maxYBox, int maxZ, CellKind kind) {
      return fillBox(minX, minYBox, minZ, maxX, maxYBox, maxZ, defaultEncodedFor(kind));
    }

    public Builder fillBox(
        int minX, int minYBox, int minZ, int maxX, int maxYBox, int maxZ, short encoded) {
      int x0 = Math.min(minX, maxX);
      int x1 = Math.max(minX, maxX);
      int y0 = Math.max(this.minY, Math.min(minYBox, maxYBox));
      int y1 = Math.min(this.maxY, Math.max(minYBox, maxYBox));
      int z0 = Math.min(minZ, maxZ);
      int z1 = Math.max(minZ, maxZ);
      for (int x = x0; x <= x1; x++) {
        for (int z = z0; z <= z1; z++) {
          markLoadedChunk(x >> 4, z >> 4);
          for (int y = y0; y <= y1; y++) {
            setCell(x, y, z, encoded);
          }
        }
      }
      return this;
    }

    /** Marks a cell as an iron door trigger (button/lever/pressure plate) while preserving kind. */
    public Builder setIronTrigger(int x, int y, int z) {
      short cur = peekCell(x, y, z);
      return setCell(x, y, z, (short) (cur | BIT_IRON_TRIGGER));
    }

    private short peekCell(int x, int y, int z) {
      if (y < minY || y > maxY) {
        return DEFAULT_AIR_CELL;
      }
      MutableSection[] secs = chunks.get(NavPos.chunkKey(x >> 4, z >> 4));
      if (secs == null) {
        return DEFAULT_AIR_CELL;
      }
      MutableSection sec = secs[Math.floorDiv(y, 16) - minSection];
      if (sec == null) {
        return DEFAULT_AIR_CELL;
      }
      if (sec.cells == null) {
        return sec.uniformCell;
      }
      return sec.cells[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)];
    }

    public static short defaultEncodedFor(CellKind kind) {
      if (kind == null) {
        return DEFAULT_AIR_CELL;
      }
      return switch (kind) {
        case AIR_PASSABLE, DOOR_WOOD_OPEN, GATE_OPEN, TRAPDOOR_OPEN ->
            NavSnapshot.encodeCell(kind, SURFACE_NONE, BIT_HEAD_CLEAR);
        case SOLID_FULL -> NavSnapshot.encodeCell(kind, 32, BIT_STANDABLE);
        case SOLID_PARTIAL -> NavSnapshot.encodeCell(kind, 16, BIT_STANDABLE);
        case CLIMBABLE, SCAFFOLDING ->
            NavSnapshot.encodeCell(
                kind,
                kind == CellKind.SCAFFOLDING ? 32 : SURFACE_NONE,
                BIT_HEAD_CLEAR | BIT_CLIMB_SUPPORT | (kind == CellKind.SCAFFOLDING ? BIT_STANDABLE : 0));
        case WATER_STILL, WATER_FLOWING ->
            NavSnapshot.encodeCell(kind, SURFACE_NONE, BIT_HEAD_CLEAR);
        case LAVA, HAZARD, PORTAL_AVOID ->
            NavSnapshot.encodeCell(kind, SURFACE_NONE, BIT_UNSAFE_BELOW);
        case DOOR_WOOD_CLOSED, DOOR_IRON_CLOSED, GATE_CLOSED ->
            NavSnapshot.encodeCell(kind, SURFACE_NONE, 0);
        case TRAPDOOR_CLOSED -> NavSnapshot.encodeCell(kind, 32, BIT_STANDABLE);
      };
    }

    public ArrayNavSnapshot build() {
      Map<Long, ChunkColumn> built = new HashMap<>((int) (chunks.size() / 0.75f) + 1);
      for (Map.Entry<Long, MutableSection[]> entry : chunks.entrySet()) {
        MutableSection[] mSecs = entry.getValue();
        Section[] outSecs = new Section[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
          if (mSecs[i] != null) {
            outSecs[i] = mSecs[i].freeze();
          }
        }
        built.put(entry.getKey(), new ChunkColumn(outSecs));
      }
      return new ArrayNavSnapshot(
          minY, maxY, borderMinX, borderMaxX, borderMinZ, borderMaxZ, built);
    }

    private static final class MutableSection {
      short uniformCell;
      short[] cells;

      MutableSection(short uniformCell) {
        this.uniformCell = uniformCell;
      }

      void set(int idx, short encoded) {
        if (cells == null) {
          if (encoded == uniformCell) {
            return;
          }
          cells = new short[SECTION_SIZE];
          Arrays.fill(cells, uniformCell);
        }
        cells[idx] = encoded;
      }

      Section freeze() {
        if (cells == null) {
          return new Section(uniformCell, null);
        }
        short first = cells[0];
        boolean allSame = true;
        for (int i = 1; i < SECTION_SIZE; i++) {
          if (cells[i] != first) {
            allSame = false;
            break;
          }
        }
        if (allSame) {
          return new Section(first, null);
        }
        return new Section((short) 0, cells.clone());
      }
    }
  }
}
