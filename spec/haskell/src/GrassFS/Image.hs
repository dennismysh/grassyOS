-- | The byte layout of a GrassFS disk, and every operation in
-- 'GrassFS.Types.Op' carried out on the bytes. This module is the normative
-- reference: the Kotlin kernel must produce the same bytes for the same
-- operations (the test disks under spec/testdisks check that).
--
-- All numbers are little-endian.
--
-- Sector 0, the superblock (the rest of the sector is zero):
--
-- > offset size field
-- >      0    8 magic "GRASSFS1"
-- >      8    2 format version (1)
-- >     10    2 sector size in bytes
-- >     12    1 log2 of sectors per cluster
-- >     13    1 copies of the allocation table
-- >     14    2 reserved, zero
-- >     16    4 first sector of the first table copy (1)
-- >     20    4 sectors per table copy
-- >     24    4 first data sector
-- >     28    4 cluster count
-- >     32    4 first cluster of the root folder (2)
-- >     36    4 total sectors
-- >     40   24 volume label, UTF-8, zero padded
--
-- The allocation table has one 32-bit entry per cluster number, from 0 to
-- @clusterCount + 1@. 0 means free; 0xFFFFFFF8 and above mean end of chain
-- (written as 0xFFFFFFFF); any other value is the next cluster. Entry 0 holds
-- 0xFFFFFFF8 and entry 1 holds 0xFFFFFFFF, both reserved as in 86-DOS, so the
-- first data cluster is cluster 2. Every copy of the table is kept identical.
--
-- A folder is a chain of clusters holding 64-byte entries:
--
-- > offset size field
-- >      0    1 status: 0 = end of folder, 0xE5 = deleted, 1 = in use
-- >      1    1 attributes: 0x10 folder, 0x01 read-only, 0x02 hidden, 0x04 system
-- >      2    1 name length in bytes (1 to 40)
-- >      3    1 reserved, zero
-- >      4    4 first cluster (0 for an empty file)
-- >      8    8 size in bytes (0 for a folder)
-- >     16    8 modified time, seconds since 1980-01-01 UTC
-- >     24   40 name, UTF-8, zero padded
--
-- Rules that make two implementations produce identical bytes:
--
-- * Clusters are always allocated one at a time, lowest free number first.
-- * A newly allocated cluster is zero-filled before data goes into it.
-- * A new entry goes in the first slot whose status is 0 or 0xE5. If there is
--   none, the folder grows by one zeroed cluster first, and the entry goes in
--   its first slot. Folder growth comes before any other allocation in the
--   same operation.
-- * Deleting sets the status to 0xE5 and frees the chain; the other bytes of
--   the entry and the data in freed clusters are left as they were.
-- * Writing a file frees its old chain first, then allocates the new one.
-- * A rename inside the same entry rewrites only the name length and name.
--   A move writes a whole new entry in the target folder first, then marks
--   the old slot 0xE5.
module GrassFS.Image
  ( Disk (..)
  , format
  , fromBytes
  , applyOp
  , applyOps
  , decode
  , clusterBytes
  , totalSectors
  , folderClusters
  , folderCount
  ) where

import Control.Monad (forM, forM_, unless, when)
import Data.Bits (shiftL, shiftR, (.&.))
import qualified Data.ByteString as B
import qualified Data.ByteString.Char8 as BC
import Data.List (sort)
import qualified Data.Map.Strict as M
import qualified Data.Set as S
import Data.Word (Word32, Word64, Word8)
import GrassFS.Model (Node (..), Tree)
import GrassFS.Types

data Disk = Disk { dGeom :: Geometry, dBytes :: B.ByteString }
  deriving (Eq, Show)

------------------------------------------------------------------------------
-- Geometry

sectorsPerCluster :: Geometry -> Int
sectorsPerCluster g = 1 `shiftL` gClusterShift g

clusterBytes :: Geometry -> Int
clusterBytes g = gSectorSize g * sectorsPerCluster g

tableSectors :: Geometry -> Int
tableSectors g = (entries * 4 + ss - 1) `div` ss
  where
    entries = fromIntegral (gClusterCount g) + 2
    ss = gSectorSize g

dataStart :: Geometry -> Int
dataStart g = 1 + gTableCopies g * tableSectors g

totalSectors :: Geometry -> Int
totalSectors g = dataStart g + fromIntegral (gClusterCount g) * sectorsPerCluster g

clusterOffset :: Geometry -> Word32 -> Int
clusterOffset g c = (dataStart g + (fromIntegral c - 2) * sectorsPerCluster g) * gSectorSize g

lastCluster :: Geometry -> Word32
lastCluster g = gClusterCount g + 1

rootCluster :: Word32
rootCluster = 2

endOfChain :: Word32
endOfChain = 0xFFFFFFFF

entrySize :: Int
entrySize = 64

------------------------------------------------------------------------------
-- Little-endian bytes

le :: Int -> Integer -> B.ByteString
le n v = B.pack [fromIntegral ((v `shiftR` (8 * i)) .&. 0xFF) | i <- [0 .. n - 1]]

getLE :: Int -> Int -> B.ByteString -> Integer
getLE n off bs = sum [fromIntegral (B.index bs (off + i)) `shiftL` (8 * i) | i <- [0 .. n - 1]]

putAt :: Int -> B.ByteString -> Disk -> Disk
putAt off bs d =
  d {dBytes = B.take off (dBytes d) <> bs <> B.drop (off + B.length bs) (dBytes d)}

------------------------------------------------------------------------------
-- Formatting and mounting

-- | A freshly formatted disk: superblock, tables with entries 0, 1 and the
-- root folder's single cluster set, and every other byte zero.
format :: Geometry -> Disk
format g = setFat rootCluster endOfChain base
  where
    size = totalSectors g * gSectorSize g
    blank = Disk g (B.replicate size 0)
    sb =
      B.concat
        [ BC.pack "GRASSFS1"
        , le 2 1
        , le 2 (fromIntegral (gSectorSize g))
        , le 1 (fromIntegral (gClusterShift g))
        , le 1 (fromIntegral (gTableCopies g))
        , le 2 0
        , le 4 1
        , le 4 (fromIntegral (tableSectors g))
        , le 4 (fromIntegral (dataStart g))
        , le 4 (fromIntegral (gClusterCount g))
        , le 4 (fromIntegral rootCluster)
        , le 4 (fromIntegral (totalSectors g))
        , B.take 24 (gLabel g <> B.replicate 24 0)
        ]
    base = setFat 1 0xFFFFFFFF (setFat 0 0xFFFFFFF8 (putAt 0 sb blank))

-- | Read the geometry back from a disk's superblock.
fromBytes :: B.ByteString -> Either String Disk
fromBytes bs = do
  when (B.length bs < 512) (Left "image shorter than one sector")
  unless (B.take 8 bs == BC.pack "GRASSFS1") (Left "bad magic")
  unless (getLE 2 8 bs == 1) (Left "unknown format version")
  let g =
        Geometry
          { gSectorSize = fromIntegral (getLE 2 10 bs)
          , gClusterShift = fromIntegral (getLE 1 12 bs)
          , gTableCopies = fromIntegral (getLE 1 13 bs)
          , gClusterCount = fromIntegral (getLE 4 28 bs)
          , gLabel = B.takeWhile (/= 0) (B.take 24 (B.drop 40 bs))
          }
  unless (getLE 4 16 bs == 1) (Left "table must start at sector 1")
  unless (getLE 4 20 bs == fromIntegral (tableSectors g)) (Left "wrong table size")
  unless (getLE 4 24 bs == fromIntegral (dataStart g)) (Left "wrong data start")
  unless (getLE 4 32 bs == fromIntegral rootCluster) (Left "root folder must start at cluster 2")
  unless (getLE 4 36 bs == fromIntegral (totalSectors g)) (Left "wrong total sectors")
  unless (B.length bs == totalSectors g * gSectorSize g) (Left "image size does not match superblock")
  Right (Disk g bs)

------------------------------------------------------------------------------
-- Allocation table

fatOffset :: Geometry -> Int -> Word32 -> Int
fatOffset g copy c = (1 + copy * tableSectors g) * gSectorSize g + 4 * fromIntegral c

getFat :: Disk -> Word32 -> Word32
getFat d c = fromIntegral (getLE 4 (fatOffset (dGeom d) 0 c) (dBytes d))

setFat :: Word32 -> Word32 -> Disk -> Disk
setFat c v d = foldr put d [0 .. gTableCopies (dGeom d) - 1]
  where
    put copy = putAt (fatOffset (dGeom d) copy c) (le 4 (fromIntegral v))

isEnd :: Word32 -> Bool
isEnd v = v >= 0xFFFFFFF8

chain :: Disk -> Word32 -> [Word32]
chain _ 0 = []
chain d c = c : rest
  where
    next = getFat d c
    rest = if isEnd next then [] else chain d next

freeClusters :: Disk -> [Word32]
freeClusters d = [c | c <- [2 .. lastCluster (dGeom d)], getFat d c == 0]

freeChain :: Word32 -> Disk -> Disk
freeChain first d = foldr (`setFat` 0) d (chain d first)

-- | Take the lowest free cluster, mark it end of chain, zero it, and link it
-- after @prev@ when there is one.
allocOne :: Maybe Word32 -> Disk -> Either FsError (Word32, Disk)
allocOne prev d = case freeClusters d of
  [] -> Left DiskFull
  c : _ ->
    let g = dGeom d
        zeroed = putAt (clusterOffset g c) (B.replicate (clusterBytes g) 0) d
        marked = setFat c endOfChain zeroed
        linked = maybe marked (\p -> setFat p c marked) prev
     in Right (c, linked)

-- | Allocate a chain for the bytes and write them. Returns the first cluster
-- (0 for no bytes).
writeData :: B.ByteString -> Disk -> Either FsError (Word32, Disk)
writeData bytes d0 = go Nothing 0 (chunks bytes) d0
  where
    cb = clusterBytes (dGeom d0)
    chunks b
      | B.null b = []
      | otherwise = B.take cb b : chunks (B.drop cb b)
    go _ first [] d = Right (first, d)
    go prev first (ch : rest) d = do
      (c, d') <- allocOne prev d
      let d'' = putAt (clusterOffset (dGeom d) c) ch d'
      go (Just c) (if first == 0 then c else first) rest d''

clustersFor :: Geometry -> Int -> Int
clustersFor g n = (n + cb - 1) `div` cb
  where
    cb = clusterBytes g

------------------------------------------------------------------------------
-- Folder entries

data Entry = Entry
  { eStatus :: Word8
  , eAttr :: Word8
  , eName :: Name
  , eFirst :: Word32
  , eSize :: Word64
  , eTime :: Integer
  }

folderAttr :: Word8
folderAttr = 0x10

isFolderEntry :: Entry -> Bool
isFolderEntry e = eAttr e .&. folderAttr /= 0

-- | Byte offsets of every slot in a folder, in order.
slots :: Disk -> Word32 -> [Int]
slots d first =
  [ clusterOffset g c + i * entrySize
  | c <- chain d first
  , i <- [0 .. clusterBytes g `div` entrySize - 1]
  ]
  where
    g = dGeom d

readEntry :: Disk -> Int -> Entry
readEntry d off =
  Entry
    { eStatus = fromIntegral (getLE 1 off bs)
    , eAttr = fromIntegral (getLE 1 (off + 1) bs)
    , eName = B.take len (B.drop (off + 24) bs)
    , eFirst = fromIntegral (getLE 4 (off + 4) bs)
    , eSize = fromIntegral (getLE 8 (off + 8) bs)
    , eTime = signed64 (getLE 8 (off + 16) bs)
    }
  where
    bs = dBytes d
    len = fromIntegral (getLE 1 (off + 2) bs)
    signed64 v = if v >= 2 ^ (63 :: Int) then v - 2 ^ (64 :: Int) else v

encodeEntry :: Entry -> B.ByteString
encodeEntry e =
  B.concat
    [ le 1 (fromIntegral (eStatus e))
    , le 1 (fromIntegral (eAttr e))
    , le 1 (fromIntegral (B.length (eName e)))
    , le 1 0
    , le 4 (fromIntegral (eFirst e))
    , le 8 (fromIntegral (eSize e))
    , le 8 (eTime e `mod` 2 ^ (64 :: Int))
    , B.take maxNameBytes (eName e <> B.replicate maxNameBytes 0)
    ]

-- | Live entries of a folder with their slot offsets, up to the end marker.
liveEntries :: Disk -> Word32 -> [(Int, Entry)]
liveEntries d first = go (slots d first)
  where
    go [] = []
    go (off : rest) =
      let e = readEntry d off
       in case eStatus e of
            0 -> []
            1 -> (off, e) : go rest
            _ -> go rest

findEntry :: Disk -> Word32 -> Name -> Maybe (Int, Entry)
findEntry d folder n = case filter (sameName n . eName . snd) (liveEntries d folder) of
  hit : _ -> Just hit
  [] -> Nothing

-- | The first reusable slot, growing the folder by a cluster when it is full.
freeSlot :: Word32 -> Disk -> Either FsError (Int, Disk)
freeSlot folder d = case [off | off <- slots d folder, getLE 1 off (dBytes d) `elem` [0, 0xE5]] of
  off : _ -> Right (off, d)
  [] -> do
    (c, d') <- allocOne (Just (last (chain d folder))) d
    Right (clusterOffset (dGeom d) c, d')

-- | Walk a folder path from the root and return its first cluster.
folderCluster :: Disk -> Path -> Either FsError Word32
folderCluster d = go rootCluster
  where
    go c [] = Right c
    go c (n : rest) = case findEntry d c n of
      Nothing -> Left NotFound
      Just (_, e)
        | isFolderEntry e -> go (eFirst e) rest
        | otherwise -> Left NotAFolder

------------------------------------------------------------------------------
-- Operations. Each one checks in the same order as 'GrassFS.Model.apply', so
-- the two agree on errors as well as on results.

splitLast :: Path -> Either FsError (Path, Name)
splitLast [] = Left BadPath
splitLast p = Right (init p, last p)

checkName :: Name -> Either FsError ()
checkName n
  | validName n = Right ()
  | otherwise = Left BadName

applyOp :: Op -> Disk -> Either FsError Disk
applyOp op d = case op of
  Mkdir p time -> do
    (parentPath, n) <- splitLast p
    checkName n
    parent <- folderCluster d parentPath
    case findEntry d parent n of
      Just _ -> Left AlreadyExists
      Nothing -> Right ()
    -- Check room for the slot (perhaps a new folder cluster) plus the new
    -- folder's own cluster before changing anything.
    let needSlot = if hasFreeSlot d parent then 0 else 1
    when (length (freeClusters d) < needSlot + 1) (Left DiskFull)
    (off, d1) <- freeSlot parent d
    (c, d2) <- allocOne Nothing d1
    Right (putAt off (encodeEntry (Entry 1 folderAttr n c 0 time)) d2)
  Write p bytes time -> do
    (parentPath, n) <- splitLast p
    checkName n
    parent <- folderCluster d parentPath
    let need = clustersFor (dGeom d) (B.length bytes)
    case findEntry d parent n of
      Just (_, e) | isFolderEntry e -> Left IsAFolder
      Just (off, e) -> do
        when (length (freeClusters d) + length (chain d (eFirst e)) < need) (Left DiskFull)
        let d1 = freeChain (eFirst e) d
        (first, d2) <- writeData bytes d1
        Right (putAt off (encodeEntry e {eStatus = 1, eFirst = first, eSize = fromIntegral (B.length bytes), eTime = time}) d2)
      Nothing -> do
        let needSlot = if hasFreeSlot d parent then 0 else 1
        when (length (freeClusters d) < needSlot + need) (Left DiskFull)
        (off, d1) <- freeSlot parent d
        (first, d2) <- writeData bytes d1
        Right (putAt off (encodeEntry (Entry 1 0 n first (fromIntegral (B.length bytes)) time)) d2)
  Delete p -> do
    (parentPath, n) <- splitLast p
    parent <- folderCluster d parentPath
    case findEntry d parent n of
      Nothing -> Left NotFound
      Just (_, e) | isFolderEntry e -> Left IsAFolder
      Just (off, e) -> Right (markDeleted off (freeChain (eFirst e) d))
  Rmdir p -> do
    (parentPath, n) <- splitLast p
    parent <- folderCluster d parentPath
    case findEntry d parent n of
      Nothing -> Left NotFound
      Just (_, e) | not (isFolderEntry e) -> Left NotAFolder
      Just (off, e)
        | not (null (liveEntries d (eFirst e))) -> Left NotEmpty
        | otherwise -> Right (markDeleted off (freeChain (eFirst e) d))
  Rename from to -> do
    (fromParentPath, fromName) <- splitLast from
    (toParentPath, toName) <- splitLast to
    checkName toName
    (srcOff, src) <- maybe (Left NotFound) Right (lookupPath d from)
    when (isFolderEntry src && map foldName from `isPrefix` map foldName toParentPath) (Left BadPath)
    if map foldName fromParentPath == map foldName toParentPath && sameName fromName toName
      then Right (putAt srcOff (encodeEntry src {eName = toName}) d)
      else do
        target <- folderCluster d toParentPath
        case findEntry d target toName of
          Just _ -> Left AlreadyExists
          Nothing -> Right ()
        unless (hasFreeSlot d target || not (null (freeClusters d))) (Left DiskFull)
        (off, d1) <- freeSlot target d
        let d2 = putAt off (encodeEntry src {eName = toName}) d1
        Right (markDeleted srcOff d2)
  where
    isPrefix a b = take (length a) b == a

markDeleted :: Int -> Disk -> Disk
markDeleted off = putAt off (B.singleton 0xE5)

hasFreeSlot :: Disk -> Word32 -> Bool
hasFreeSlot d folder = any (\off -> getLE 1 off (dBytes d) `elem` [0, 0xE5]) (slots d folder)

-- | Find the entry for a full path. A file in the middle of the path counts
-- as not found, as in 'GrassFS.Model.lookupNode'.
lookupPath :: Disk -> Path -> Maybe (Int, Entry)
lookupPath _ [] = Nothing
lookupPath d p = go rootCluster p
  where
    go c [n] = findEntry d c n
    go c (n : rest) = case findEntry d c n of
      Just (_, e) | isFolderEntry e -> go (eFirst e) rest
      _ -> Nothing
    go _ [] = Nothing

applyOps :: [Op] -> Disk -> Either FsError Disk
applyOps [] d = Right d
applyOps (o : os) d = applyOp o d >>= applyOps os

------------------------------------------------------------------------------
-- Decoding and checking

-- | Read the tree back from a disk, checking every structural rule: identical
-- table copies, valid chains, no cluster used twice, no allocated cluster left
-- unreachable, chain lengths matching file sizes, and clean entries.
decode :: Disk -> Either String Tree
decode d = do
  let g = dGeom d
      copies = gTableCopies g
      tableLen = tableSectors g * gSectorSize g
      table i = B.take tableLen (B.drop ((1 + i * tableSectors g) * gSectorSize g) (dBytes d))
  forM_ [1 .. copies - 1] $ \i ->
    unless (table i == table 0) (Left ("table copy " ++ show i ++ " differs"))
  unless (getFat d 0 == 0xFFFFFFF8 && getFat d 1 == 0xFFFFFFFF) (Left "reserved entries changed")
  (tree, used) <- folder rootCluster S.empty
  let allocated = S.fromList [c | c <- [2 .. lastCluster g], getFat d c /= 0]
  unless (allocated == used) (Left ("unreachable clusters: " ++ show (sort (S.toList (allocated `S.difference` used)))))
  Right tree
  where
    g' = dGeom d
    walk :: Word32 -> S.Set Word32 -> Either String ([Word32], S.Set Word32)
    walk 0 seen = Right ([], seen)
    walk c seen
      | c < 2 || c > lastCluster g' = Left ("cluster out of range: " ++ show c)
      | S.member c seen = Left ("cluster used twice: " ++ show c)
      | otherwise =
          let next = getFat d c
           in if next == 0
                then Left ("chain runs into a free cluster at " ++ show c)
                else
                  if isEnd next
                    then Right ([c], S.insert c seen)
                    else do
                      (rest, seen') <- walk next (S.insert c seen)
                      Right (c : rest, seen')
    folder :: Word32 -> S.Set Word32 -> Either String (Tree, S.Set Word32)
    folder first seen0 = do
      (cs, seen1) <- walk first seen0
      when (null cs) (Left "folder without a cluster")
      let entries = liveEntries d first
      foldEntries entries M.empty seen1
    foldEntries [] acc seen = Right (acc, seen)
    foldEntries ((off, e) : rest) acc seen = do
      let raw = B.take entrySize (B.drop off (dBytes d))
          len = B.length (eName e)
      unless (B.index raw 3 == 0) (Left "reserved entry byte is not zero")
      unless (B.all (== 0) (B.drop (24 + len) raw)) (Left "name padding is not zero")
      unless (validName (eName e)) (Left ("invalid name " ++ show (eName e)))
      when (M.member (foldName (eName e)) acc) (Left ("duplicate name " ++ show (eName e)))
      (node, seen') <-
        if isFolderEntry e
          then do
            unless (eSize e == 0) (Left "folder with a size")
            (kids, s) <- folder (eFirst e) seen
            Right (Folder (eName e) (eTime e) kids, s)
          else do
            (cs, s) <- walk (eFirst e) seen
            let size = fromIntegral (eSize e)
            unless (length cs == clustersFor g' size) (Left ("chain length wrong for " ++ show (eName e)))
            bytes <- forM cs (\c -> Right (B.take (clusterBytes g') (B.drop (clusterOffset g' c) (dBytes d))))
            Right (File (eName e) (B.take size (B.concat bytes)) (eTime e), s)
      foldEntries rest (M.insert (foldName (eName e)) node acc) seen'

-- | Clusters held by all folders, the root included. Used by the tests to see
-- that folders grow.
folderClusters :: Disk -> Int
folderClusters d = go rootCluster
  where
    go c = length (chain d c) + sum [go (eFirst e) | (_, e) <- liveEntries d c, isFolderEntry e]

-- | Folders on the disk, the root included.
folderCount :: Disk -> Int
folderCount d = go rootCluster
  where
    go c = 1 + sum [go (eFirst e) | (_, e) <- liveEntries d c, isFolderEntry e]
