-- | The abstract meaning of a GrassFS disk: a tree of folders and files, with
-- no clusters, tables or byte offsets. 'GrassFS.Image' must agree with this
-- model for every sequence of operations (see the properties in Main.hs).
module GrassFS.Model
  ( Node (..)
  , Tree
  , emptyTree
  , apply
  , applyAll
  , lookupNode
  , listing
  ) where

import qualified Data.ByteString as B
import qualified Data.Map.Strict as M
import GrassFS.Types

-- | A folder's children are keyed by their case-folded name; each node keeps
-- the name as it was written.
data Node
  = File { nName :: Name, nData :: B.ByteString, nTime :: Time }
  | Folder { nName :: Name, nTime :: Time, nChildren :: Tree }
  deriving (Eq, Show)

type Tree = M.Map Name Node

emptyTree :: Tree
emptyTree = M.empty

lookupNode :: Path -> Tree -> Maybe Node
lookupNode [] _ = Nothing
lookupNode [n] t = M.lookup (foldName n) t
lookupNode (n : rest) t = case M.lookup (foldName n) t of
  Just (Folder _ _ kids) -> lookupNode rest kids
  _ -> Nothing

-- | Run one operation. Errors leave the tree unchanged.
apply :: Op -> Tree -> Either FsError Tree
apply op t = case op of
  Mkdir p time -> do
    (parent, n) <- splitLast p
    checkName n
    atFolder parent t $ \kids ->
      if M.member (foldName n) kids
        then Left AlreadyExists
        else Right (M.insert (foldName n) (Folder n time M.empty) kids)
  Write p bytes time -> do
    (parent, n) <- splitLast p
    checkName n
    atFolder parent t $ \kids -> case M.lookup (foldName n) kids of
      Just Folder {} -> Left IsAFolder
      Just (File old _ _) -> Right (M.insert (foldName n) (File old bytes time) kids)
      Nothing -> Right (M.insert (foldName n) (File n bytes time) kids)
  Delete p -> do
    (parent, n) <- splitLast p
    atFolder parent t $ \kids -> case M.lookup (foldName n) kids of
      Nothing -> Left NotFound
      Just Folder {} -> Left IsAFolder
      Just File {} -> Right (M.delete (foldName n) kids)
  Rmdir p -> do
    (parent, n) <- splitLast p
    atFolder parent t $ \kids -> case M.lookup (foldName n) kids of
      Nothing -> Left NotFound
      Just File {} -> Left NotAFolder
      Just (Folder _ _ sub)
        | M.null sub -> Right (M.delete (foldName n) kids)
        | otherwise -> Left NotEmpty
  Rename from to -> do
    (fromParent, fromName) <- splitLast from
    (toParent, toName) <- splitLast to
    checkName toName
    node <- maybe (Left NotFound) Right (lookupNode from t)
    -- A folder cannot move inside itself.
    case node of
      Folder {} | map foldName from `isPrefixOf'` map foldName toParent -> Left BadPath
      _ -> Right ()
    if map foldName fromParent == map foldName toParent && sameName fromName toName
      then -- Same entry: only the written case of the name changes.
        atFolder fromParent t $ \kids ->
          Right (M.insert (foldName toName) (node {nName = toName}) kids)
      else do
        _ <- folderAt toParent t
        case lookupNode to t of
          Just _ -> Left AlreadyExists
          Nothing -> Right ()
        removed <- atFolder fromParent t (Right . M.delete (foldName fromName))
        atFolder toParent removed $ \kids ->
          Right (M.insert (foldName toName) (node {nName = toName}) kids)
  where
    isPrefixOf' a b = take (length a) b == a

applyAll :: [Op] -> Tree -> Either FsError Tree
applyAll [] t = Right t
applyAll (o : os) t = apply o t >>= applyAll os

splitLast :: Path -> Either FsError (Path, Name)
splitLast [] = Left BadPath
splitLast p = Right (init p, last p)

checkName :: Name -> Either FsError ()
checkName n
  | validName n = Right ()
  | otherwise = Left BadName

folderAt :: Path -> Tree -> Either FsError Tree
folderAt [] t = Right t
folderAt (n : rest) t = case M.lookup (foldName n) t of
  Just (Folder _ _ kids) -> folderAt rest kids
  Just File {} -> Left NotAFolder
  Nothing -> Left NotFound

-- | Change the children of the folder at a path.
atFolder :: Path -> Tree -> (Tree -> Either FsError Tree) -> Either FsError Tree
atFolder [] t f = f t
atFolder (n : rest) t f = case M.lookup (foldName n) t of
  Just (Folder name time kids) -> do
    kids' <- atFolder rest kids f
    Right (M.insert (foldName n) (Folder name time kids') t)
  Just File {} -> Left NotAFolder
  Nothing -> Left NotFound

-- | Every node with its full path, in a stable order. Used for manifests.
listing :: Tree -> [(Path, Node)]
listing = go []
  where
    go prefix t =
      concat
        [ (path, node) : case node of
            Folder _ _ kids -> go path kids
            File {} -> []
        | node <- M.elems t
        , let path = prefix ++ [nName node]
        ]
