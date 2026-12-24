-- | Shared types for the GrassFS reference model.
--
-- GrassFS is the grassyOS file system. Its design follows the FAT file system
-- of Tim Paterson's 86-DOS 1.00 (1981): a table with one entry per cluster,
-- where each entry holds the number of the next cluster of the file. See
-- 'GrassFS.Image' for the byte layout and 'GrassFS.Model' for the meaning.
module GrassFS.Types
  ( Name
  , Path
  , Time
  , Op (..)
  , FsError (..)
  , Geometry (..)
  , defaultGeometry
  , maxNameBytes
  , validName
  , foldName
  , sameName
  , showPath
  , parsePath
  ) where

import qualified Data.ByteString as B
import qualified Data.ByteString.Char8 as BC
import Data.Word (Word8, Word32)

-- | One path component: 1 to 40 bytes of UTF-8. Kept as raw bytes, so the
-- model never depends on a Unicode library.
type Name = B.ByteString

-- | A path from the root folder. The empty list is the root itself.
type Path = [Name]

-- | Seconds since 1980-01-01 00:00:00 UTC. 1980 is the epoch 86-DOS used for
-- its directory dates.
type Time = Integer

-- | The operations the reference model defines. Every kernel file call reduces
-- to these when it changes the disk.
data Op
  = Mkdir Path Time
  -- ^ Make an empty folder.
  | Write Path B.ByteString Time
  -- ^ Create a file, or replace the whole content of an existing one.
  | Delete Path
  -- ^ Remove a file.
  | Rmdir Path
  -- ^ Remove an empty folder.
  | Rename Path Path
  -- ^ Rename a file or folder, or move it to another folder.
  deriving (Eq, Show)

data FsError
  = NotFound
  | AlreadyExists
  | IsAFolder
  | NotAFolder
  | NotEmpty
  | BadName
  | BadPath
  | DiskFull
  deriving (Eq, Show)

-- | How a disk is laid out, chosen when it is formatted.
data Geometry = Geometry
  { gSectorSize :: Int
  -- ^ Bytes per sector. A power of two, at least 512.
  , gClusterShift :: Int
  -- ^ log2 of sectors per cluster, as 86-DOS stored @CLUSSHFT@.
  , gTableCopies :: Int
  -- ^ Copies of the allocation table, as 86-DOS stored @FATCNT@.
  , gClusterCount :: Word32
  -- ^ Data clusters on the disk. Valid cluster numbers run from 2 to
  -- @clusterCount + 1@.
  , gLabel :: B.ByteString
  -- ^ Volume label, up to 24 bytes.
  }
  deriving (Eq, Show)

defaultGeometry :: Geometry
defaultGeometry = Geometry
  { gSectorSize = 512
  , gClusterShift = 0
  , gTableCopies = 2
  , gClusterCount = 64
  , gLabel = BC.pack "GRASSY"
  }

maxNameBytes :: Int
maxNameBytes = 40

-- | A name is valid when it has 1 to 40 bytes, is not "." or "..", and holds
-- no slash, NUL, or wildcard character.
validName :: Name -> Bool
validName n =
  not (B.null n)
    && B.length n <= maxNameBytes
    && n /= BC.pack "."
    && n /= BC.pack ".."
    && B.all (`notElem` forbidden) n
  where
    forbidden = map (fromIntegral . fromEnum) "/\0*?" :: [Word8]

-- | Names match without regard to ASCII letter case, as 86-DOS names did.
-- Case is kept as written.
foldName :: Name -> Name
foldName = B.map lower
  where
    lower w
      | w >= 65 && w <= 90 = w + 32
      | otherwise = w

sameName :: Name -> Name -> Bool
sameName a b = foldName a == foldName b

showPath :: Path -> String
showPath [] = "/"
showPath p = concatMap (('/' :) . BC.unpack) p

-- | Parse "/a/b" into ["a", "b"]. Used by the test-disk scripts.
parsePath :: String -> Path
parsePath = map BC.pack . filter (not . null) . splitOn '/'
  where
    splitOn c s = case break (== c) s of
      (a, []) -> [a]
      (a, _ : rest) -> a : splitOn c rest
